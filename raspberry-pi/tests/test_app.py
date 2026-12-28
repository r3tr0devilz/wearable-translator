import http.client
import json
import threading
from dataclasses import replace

import pytest

from wearable_translator.app import KEEP_LINES, AppServer, make_code
from wearable_translator.config import App, Config, ConfigError
from wearable_translator.core import Heard, Line, Session

CONFIG = replace(Config(), app=App(enabled=True, port=0))
HEARD = Heard("lt-LT", "Laba diena", {"sk": "Dobrý deň"})


@pytest.fixture
def app():
    switched = []
    server = AppServer(CONFIG, "secret-code", switched.append)
    server.switched = switched
    server.start()
    yield server
    server.close()


def call(app, method, path, body=None, **headers):
    connection = http.client.HTTPConnection("127.0.0.1", app.port, timeout=5)
    connection.request(method, path, body, {k.replace("_", "-"): v for k, v in headers.items()})
    return connection.getresponse()


def sign_in(app):
    response = call(app, "POST", "/login", "code=secret-code")
    assert response.status == 303
    cookie = response.getheader("Set-Cookie")
    assert "HttpOnly" in cookie and "SameSite=Strict" in cookie
    return cookie.split(";")[0]


def next_event(stream):
    while not (line := stream.readline()).startswith(b"data: "):
        assert line, "stream closed"
    return json.loads(line[6:])


def test_nothing_is_shown_without_the_code(app):
    app.show(Line(1, "others", "lt", "sk", "slaptas", 0))
    assert b"access code" in call(app, "GET", "/").read()
    assert call(app, "GET", "/events").status == 401
    assert call(app, "GET", "/events", Cookie="translator=wrong").status == 401
    assert call(app, "POST", "/listening", "on", X_Translator="1").status == 401
    assert call(app, "POST", "/login", "code=wrong").status == 401
    assert app.switched == []


def test_signed_in_phone_follows_and_controls(app):
    cookie = sign_in(app)
    assert b'data-mode="live"' in call(app, "GET", "/", Cookie=cookie).read()
    app.show(Line(1, "others", "lt", "sk", "Labas", 0))
    stream = call(app, "GET", "/events", Cookie=cookie)
    hello = next_event(stream)
    assert (hello["wearer"], hello["lines"][0]["original"]) == ("sk", "Labas")
    app.show(Line(1, "others", "lt", "sk", "Labas", 0, "Ahoj", "done"))
    assert next_event(stream)["line"]["translation"] == "Ahoj"
    app.set_listening(True)
    assert next_event(stream) == {"type": "listening", "on": True}

    ok = {"Cookie": cookie, "X_Translator": "1"}
    assert call(app, "POST", "/listening", "off", **ok).status == 204
    assert app.switched == [False]
    assert call(app, "POST", "/clear", **ok).status == 204
    assert next_event(stream) == {"type": "clear"}
    # Another website could send the cookie-less or header-less version only.
    assert call(app, "POST", "/listening", "on", Cookie=cookie).status == 401


def test_history_is_limited(app):
    for i in range(KEEP_LINES + 5):
        app.show(Line(i, "others", "lt", "sk", "x", 0))
    assert len(app.join().get()["lines"]) == KEEP_LINES


def test_code_rules():
    assert len(make_code("")) == 6
    assert make_code(" long enough ") == "long enough"
    with pytest.raises(ConfigError):
        make_code("123")


def test_demo_has_no_live_parts():
    server = AppServer(CONFIG, None, None)
    server.start()
    assert b'data-mode="demo"' in call(server, "GET", "/").read()
    assert call(server, "GET", "/events").status == 404
    assert call(server, "POST", "/listening", "on").status == 404
    server.close()


def run_session(translate=None, play=lambda *a: None, during=None):
    shown = []
    kwargs = {"translate": translate} if translate else {}
    session = Session(CONFIG, lambda text, who: b"x", play, show=shown.append, **kwargs)
    session.handle(HEARD if not translate else Heard("lt", "Laba diena"))
    if during:
        during(session)
    session.close()
    return [(line.status, line.translation) for line in shown]


def test_a_sentence_is_shown_at_every_step():
    assert run_session() == [(s, "Dobrý deň") for s in ("ready", "ready", "speaking", "done")]
    assert run_session(lambda *a: "Ahoj") == [
        ("translating", ""), ("ready", "Ahoj"), ("speaking", "Ahoj"), ("done", "Ahoj")]


def test_failures_and_muting_are_shown():
    def broken(*args):
        raise OSError("offline")
    assert run_session(broken)[-1] == ("failed", "")

    started, release = threading.Event(), threading.Event()

    def slow(*args):
        started.set()
        release.wait(5)
        return "Ahoj"

    def mute(session):
        started.wait(5)
        session.discard_pending()
        release.set()
    assert run_session(slow, during=mute)[-1] == ("muted", "Ahoj")
