"""Serves the phone app: one page, a live event stream, and the mute switch.

Uses only the standard library. The conversation is kept in memory, never on disk.
"""

import hashlib
import hmac
import json
import logging
import queue
import secrets
import socket
import threading
import time
from collections import OrderedDict
from collections.abc import Callable
from dataclasses import asdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from importlib.resources import files
from urllib.parse import parse_qs

from .config import Config, ConfigError
from .core import Line

log = logging.getLogger(__name__)

KEEP_LINES = 200
MAX_VIEWERS = 20
KEEPALIVE_SECONDS = 15
COOKIE = "translator"


def make_code(chosen: str) -> str:
    """The access code: the one you set, or a new random one."""
    chosen = chosen.strip()
    if not chosen:
        return f"{secrets.randbelow(10**6):06}"
    if len(chosen) < 6:
        raise ConfigError("TRANSLATOR_APP_CODE must have at least 6 characters")
    return chosen


class AppServer:
    """`code=None` serves the demo, which has no real conversation in it."""

    def __init__(self, config: Config, code: str | None,
                 on_switch: Callable[[bool], None] | None):
        self.code = code
        self.on_switch = on_switch
        self._lock = threading.Lock()
        self._lines: OrderedDict[int, dict] = OrderedDict()
        self._viewers: set[queue.Queue] = set()
        self._state = {
            "run": secrets.token_hex(4),
            "listening": False,
            "service": config.service.name,
            "wearer": config.wearer.language,
            "others": config.others.language,
        }
        self.login_lock = threading.Lock()
        handler = type("Handler", (_Handler,), {"app": self})
        self._http = ThreadingHTTPServer(("0.0.0.0", config.app.port), handler)
        self._http.daemon_threads = True
        self.port = self._http.server_port

    def start(self) -> None:
        threading.Thread(target=self._http.serve_forever, name="app", daemon=True).start()
        log.info("app: open http://%s:%s on your phone%s", _address(), self.port,
                 f", access code {self.code}" if self.code else "")

    def close(self) -> None:
        with self._lock:
            for viewer in self._viewers:
                viewer.put(None)
        self._http.shutdown()
        self._http.server_close()

    def show(self, line: Line) -> None:
        with self._lock:
            self._lines[line.id] = asdict(line)
            while len(self._lines) > KEEP_LINES:
                self._lines.popitem(last=False)
            self._send({"type": "line", "line": self._lines.get(line.id)})

    def set_listening(self, on: bool) -> None:
        with self._lock:
            self._state["listening"] = on
            self._send({"type": "listening", "on": on})

    def clear(self) -> None:
        with self._lock:
            self._lines.clear()
            self._send({"type": "clear"})

    def join(self) -> queue.Queue | None:
        """Start following. The first event holds everything so far."""
        with self._lock:
            if len(self._viewers) >= MAX_VIEWERS:
                return None
            viewer: queue.Queue = queue.Queue()
            viewer.put({"type": "hello", **self._state, "lines": list(self._lines.values())})
            self._viewers.add(viewer)
            return viewer

    def leave(self, viewer: queue.Queue) -> None:
        with self._lock:
            self._viewers.discard(viewer)

    def _send(self, event: dict) -> None:
        for viewer in self._viewers:
            viewer.put(event)

    def session(self) -> str:
        """Cookie value. Derived from the code, so a restart keeps phones signed in."""
        return hmac.new((self.code or "").encode(), b"translator-app", hashlib.sha256).hexdigest()


def _address() -> str:
    """This machine's address on the local network. Sends nothing."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))
            return s.getsockname()[0]
    except OSError:
        return socket.gethostname()


def page(demo: bool) -> bytes:
    html = files(__package__).joinpath("app.html").read_text(encoding="utf-8")
    return html.replace('data-mode="live"', 'data-mode="demo"' if demo else 'data-mode="live"',
                        1).encode()


class _Handler(BaseHTTPRequestHandler):
    app: AppServer
    timeout = 60

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/":
            if self._allowed():
                self._reply(200, page(demo=self.app.code is None))
            else:
                self._login_page()
        elif path == "/events" and self.app.code is not None:
            self._events() if self._allowed() else self._reply(401)
        else:
            self._reply(404)

    def do_POST(self):
        if self.app.code is None:
            return self._reply(404)
        size = int(self.headers.get("Content-Length") or 0)
        if not 0 <= size <= 1000:
            return self._reply(413)
        body = self.rfile.read(size).decode("utf-8", "replace")
        if self.path == "/login":
            return self._login(body)
        # Other websites cannot add this header, so they cannot press our buttons.
        if not self._allowed() or self.headers.get("X-Translator") != "1":
            return self._reply(401)
        if self.path == "/clear":
            self.app.clear()
            return self._reply(204)
        if self.path == "/listening" and body in ("on", "off"):
            self.app.on_switch(body == "on")
            return self._reply(204)
        self._reply(404)

    def _allowed(self) -> bool:
        if self.app.code is None:
            return True
        cookies = (c.strip().partition("=") for c in self.headers.get("Cookie", "").split(";"))
        return any(name == COOKIE and hmac.compare_digest(value.encode(), self.app.session().encode())
                   for name, _, value in cookies)

    def _login(self, body: str) -> None:
        given = parse_qs(body).get("code", [""])[0].strip()
        # One attempt at a time, and a wrong one costs a second: guessing takes days.
        with self.app.login_lock:
            right = hmac.compare_digest(given.encode(), self.app.code.encode())
            if not right:
                time.sleep(1)
        if not right:
            return self._login_page("That code is not right. Try again.")
        self._reply(303, headers={
            "Location": "/",
            "Set-Cookie": f"{COOKIE}={self.app.session()}; HttpOnly; SameSite=Strict; "
                          "Path=/; Max-Age=31536000"})

    def _login_page(self, message: str = "") -> None:
        html = files(__package__).joinpath("login.html").read_text(encoding="utf-8")
        self._reply(401 if message else 200, html.replace("<!--message-->", message).encode())

    def _events(self) -> None:
        viewer = self.app.join()
        if viewer is None:
            return self._reply(503)
        try:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            while True:
                try:
                    event = viewer.get(timeout=KEEPALIVE_SECONDS)
                except queue.Empty:
                    self.wfile.write(b": still here\n\n")
                    continue
                if event is None:
                    return
                self.wfile.write(f"data: {json.dumps(event)}\n\n".encode())
        except OSError:
            pass  # the phone went away
        finally:
            self.app.leave(viewer)

    def _reply(self, status: int, body: bytes = b"", headers: dict | None = None) -> None:
        self.send_response(status)
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        if body:
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Security-Policy",
                             "default-src 'none'; style-src 'unsafe-inline'; "
                             "script-src 'unsafe-inline'; connect-src 'self'; "
                             "img-src data:; form-action 'self'; frame-ancestors 'none'")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass
