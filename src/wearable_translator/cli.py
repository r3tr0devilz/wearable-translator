import argparse
import logging
import os
import signal
import sys
import threading
import time
import wave
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace

from . import config as config_module
from . import services
from .app import AppServer, make_code
from .audio import CHUNK_FRAMES, RATE, Player, open_microphone
from .core import CONTEXT_SENTENCES, Heard, Output, Session, route

log = logging.getLogger("wearable_translator")


class Device:
    """Joins the microphone, the translator and the mute button."""

    def __init__(self, listener, session, set_led=lambda on: None):
        self._listener = listener
        self._session = session
        self._set_led = set_led
        self._lock = threading.Lock()
        self.listening = False

    def on_audio(self, pcm: bytes) -> None:
        if self.listening:
            self._listener.push(self._session.gate.filter(pcm))

    def on_heard(self, heard: Heard) -> None:
        # Services can still deliver a last sentence while they are being stopped.
        if self.listening:
            self._session.handle(heard)

    def set_listening(self, on: bool) -> None:
        with self._lock:
            if on == self.listening:
                return
            if on:
                self.listening = True
                try:
                    self._listener.start()
                except Exception:
                    self.listening = False
                    raise
                self._set_led(True)
            else:
                self.listening = False
                self._session.discard_pending()
                self._listener.stop()
                self._set_led(False)  # off only once nothing is being sent
            log.info("listening" if on else "muted")

    def toggle(self) -> None:
        self.set_listening(not self.listening)


def run(config) -> int:
    services.check_keys(config)
    done = threading.Event()
    errors = []

    def fail(message: str) -> None:
        errors.append(message)
        done.set()

    app = None
    if config.app.enabled:
        app = AppServer(config, make_code(os.environ.get("TRANSLATOR_APP_CODE", "")),
                        lambda on: switch(on))
    session = Session(config, services.synthesizer(config), Player(config.audio),
                      services.translator(config), show=app.show if app else lambda line: None)
    listener = services.listener(config, lambda heard: device.on_heard(heard), fail)

    set_led, button = (lambda on: None), None
    if config.board.enabled:
        from gpiozero import LED, Button
        led = LED(config.board.led_pin)
        set_led = lambda on: led.on() if on else led.off()  # noqa: E731
        button = Button(config.board.button_pin, bounce_time=0.05)

    def show_listening(on: bool) -> None:
        set_led(on)
        if app:
            app.set_listening(on)

    device = Device(listener, session, show_listening)

    def switch(on: bool | None = None) -> None:
        """Turn listening on or off, or flip it when `on` is not given."""
        try:
            device.toggle() if on is None else device.set_listening(on)
        except Exception as exc:
            fail(f"could not switch listening: {exc}")

    if button is not None:
        button.when_pressed = lambda: switch()
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, lambda *_: done.set())

    if app:
        app.start()
    try:
        with open_microphone(config.audio, device.on_audio):
            device.set_listening(True)
            done.wait()
            device.set_listening(False)
    finally:
        if app:
            app.close()
    if errors:
        # Exit instead of retrying here: systemd restarts us with a clean state.
        log.error("stopped: %s", errors[0])
        return 1
    return 0


def _read_wav(path: str) -> bytes:
    with wave.open(path, "rb") as wav:
        if (wav.getframerate(), wav.getsampwidth(), wav.getnchannels()) != (RATE, 2, 1):
            raise config_module.ConfigError(
                f"{path} must be 16 kHz 16-bit mono. Convert it with: "
                "ffmpeg -i input -ar 16000 -ac 1 -sample_fmt s16 output.wav")
        return wav.readframes(wav.getnframes())


def translate_audio(config, audio: bytes) -> list[str]:
    """Send a recording through the configured service. Returns lines to print."""
    heard: list[Heard] = []
    errors: list[str] = []
    listener = services.listener(config, heard.append, errors.append)
    listener.start()
    try:
        # Real-time speed, because these are live services.
        step = CHUNK_FRAMES * 2
        started = time.monotonic()
        for n, i in enumerate(range(0, len(audio), step), start=1):
            if errors:
                break
            listener.push(audio[i:i + step])
            time.sleep(max(0, started + n * CHUNK_FRAMES / RATE - time.monotonic()))
        listener.end_of_audio()
        if not errors and not listener.finished.wait(timeout=60):
            errors.append("timed out waiting for the service")
    finally:
        listener.stop()

    translate = services.translator(config)
    lines = []
    earlier: list[Heard] = []
    for sentence in heard:
        lines.append(f"[{sentence.locale or '?'}] {sentence.text}")
        to = route(sentence, config)
        if to is None:
            lines.append("  -> ignored")
            continue
        started = time.monotonic()
        try:
            text = translate(sentence, to, tuple(earlier[-CONTEXT_SENTENCES:]))
        except Exception as exc:
            errors.append(f"translation failed: {exc}")
            break
        earlier.append(sentence)
        extra = time.monotonic() - started
        note = f"  (+{extra:.1f} s to translate)" if services.translates_separately(config) else ""
        lines.append(f"  -> {to.output.value}: {text.strip()}{note}")
    if errors:
        raise services.ServiceError("\n".join([*lines, f"error: {errors[0]}"]))
    return lines or ["(nothing recognized)"]


def translate_file(config, path: str) -> int:
    audio = _read_wav(path)
    services.check_keys(config)
    print("\n".join(translate_audio(config, audio)))
    return 0


def compare(config, path: str) -> int:
    """Run one recording through every service that has its keys set."""
    audio = _read_wav(path)
    ready, failed = [], False
    for name in config_module.SERVICES:
        candidate = replace(config, service=replace(config.service, name=name))
        missing = services.missing_keys(candidate)
        if missing:
            print(f"skipping {name}: {' and '.join(missing)} not set")
        else:
            ready.append(candidate)
    if not ready:
        raise config_module.ConfigError("no service has its keys set")

    with ThreadPoolExecutor(len(ready)) as pool:
        jobs = [(c.service.name, pool.submit(translate_audio, c, audio)) for c in ready]
        for name, job in jobs:
            print(f"\n== {name} ==")
            try:
                print("\n".join(job.result()))
            except Exception as exc:
                failed = True
                print(exc)
    return 1 if failed else 0


def demo(config) -> int:
    server = AppServer(config, code=None, on_switch=None)
    server.start()
    print("Press Ctrl+C to stop.")
    try:
        threading.Event().wait()
    except KeyboardInterrupt:
        server.close()
    return 0


def tone(config, output: Output) -> int:
    """Half a second of beep, to check wiring and volume."""
    import math
    from array import array
    samples = (int(12000 * math.sin(2 * math.pi * 440 * i / RATE)) for i in range(RATE // 2))
    Player(config.audio)(array("h", samples).tobytes(), output)
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(prog="wearable-translator")
    parser.add_argument("-c", "--config", help="path to config.toml")
    parser.add_argument("-s", "--service", choices=config_module.SERVICES,
                        help="use this service instead of the one in the config")
    parser.add_argument("-v", "--verbose", action="store_true")
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("run", help="start translating")
    p.add_argument("--app", action="store_true", help="also show the conversation in the app")
    commands.add_parser("demo", help="try the app with a sample conversation, no keys needed")
    commands.add_parser("devices", help="list audio devices")
    p = commands.add_parser("tone", help="play a beep on one output")
    p.add_argument("output", choices=[o.value for o in Output])
    p = commands.add_parser("file", help="translate a WAV recording and print the result")
    p.add_argument("wav")
    p = commands.add_parser("compare", help="translate a WAV with every service you have keys for")
    p.add_argument("wav")
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format="%(levelname)s %(message)s")
    try:
        config = config_module.load(args.config)
        if args.service:
            config = replace(config, service=replace(config.service, name=args.service))
        if args.command == "demo":
            return demo(config)
        if args.command == "run":
            if args.app:
                config = replace(config, app=replace(config.app, enabled=True))
            return run(config)
        if args.command == "file":
            return translate_file(config, args.wav)
        if args.command == "compare":
            return compare(config, args.wav)
        if args.command == "tone":
            return tone(config, Output(args.output))
        import sounddevice as sd
        print(sd.query_devices())
        return 0
    except services.ServiceError as exc:
        print(exc, file=sys.stderr)
        return 1
    except (config_module.ConfigError, OSError, ValueError, wave.Error) as exc:
        # sounddevice raises ValueError for an unknown device name.
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
