import argparse
import logging
import os
import signal
import sys
import threading
import wave

from . import config as config_module
from .audio import CHUNK_FRAMES, RATE, Player, open_microphone
from .core import Heard, Output, Session, route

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

    def set_listening(self, on: bool) -> None:
        with self._lock:
            if on == self.listening:
                return
            if on:
                self._listener.start()
                self.listening = True
                self._set_led(True)
            else:
                self.listening = False
                self._session.discard_pending()
                self._listener.stop()
                self._set_led(False)  # off only once nothing is being sent
            log.info("listening" if on else "muted")

    def toggle(self) -> None:
        self.set_listening(not self.listening)


def _key() -> str:
    key = os.environ.get("AZURE_SPEECH_KEY", "").strip()
    if not key:
        raise config_module.ConfigError("set AZURE_SPEECH_KEY to your Azure Speech key")
    return key


def run(config) -> int:
    key = _key()
    from .azure import Listener, Synthesizer

    done = threading.Event()
    errors = []

    def fail(message: str) -> None:
        errors.append(message)
        done.set()

    session = Session(config, Synthesizer(config, key), Player(config.audio))
    listener = Listener(config, key, session.handle, fail)

    set_led, button = (lambda on: None), None
    if config.board.enabled:
        from gpiozero import LED, Button
        led = LED(config.board.led_pin)
        set_led = lambda on: led.on() if on else led.off()  # noqa: E731
        button = Button(config.board.button_pin, bounce_time=0.05)

    device = Device(listener, session, set_led)

    def toggle() -> None:
        try:
            device.toggle()
        except Exception as exc:
            fail(f"could not switch listening: {exc}")

    if button is not None:
        button.when_pressed = toggle
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, lambda *_: done.set())

    with open_microphone(config.audio, device.on_audio):
        device.set_listening(True)
        done.wait()
        device.set_listening(False)
    if errors:
        # Exit instead of retrying here: systemd restarts us with a clean state.
        log.error("stopped: %s", errors[0])
        return 1
    return 0


def translate_file(config, path: str) -> int:
    """Send a recording through the real service and print what would be said."""
    with wave.open(path, "rb") as wav:
        if (wav.getframerate(), wav.getsampwidth(), wav.getnchannels()) != (RATE, 2, 1):
            raise config_module.ConfigError(
                f"{path} must be 16 kHz 16-bit mono. Convert it with: "
                "ffmpeg -i input -ar 16000 -ac 1 -sample_fmt s16 output.wav")
        audio = wav.readframes(wav.getnframes())

    key = _key()
    from .azure import Listener

    errors = []
    listener = Listener(config, key, lambda h: _show(h, config), errors.append)
    listener.start()
    step = CHUNK_FRAMES * 2
    for i in range(0, len(audio), step):
        listener.push(audio[i:i + step])
    listener.end_of_audio()
    finished = listener.finished.wait(timeout=60 + len(audio) / (RATE * 2))
    listener.stop()
    if not finished:
        errors.append("timed out waiting for the service")
    for error in errors:
        print(f"error: {error}", file=sys.stderr)
    return 1 if errors else 0


def _show(heard: Heard, config) -> None:
    reply = route(heard, config)
    print(f"[{heard.locale}] {heard.text}")
    print(f"  -> {reply.output.value}: {reply.text}" if reply else "  -> ignored", flush=True)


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
    parser.add_argument("-v", "--verbose", action="store_true")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("run", help="start translating")
    commands.add_parser("devices", help="list audio devices")
    p = commands.add_parser("tone", help="play a beep on one output")
    p.add_argument("output", choices=[o.value for o in Output])
    p = commands.add_parser("file", help="translate a WAV recording and print the result")
    p.add_argument("wav")
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format="%(levelname)s %(message)s")
    try:
        config = config_module.load(args.config)
        if args.command == "run":
            return run(config)
        if args.command == "file":
            return translate_file(config, args.wav)
        if args.command == "tone":
            return tone(config, Output(args.output))
        import sounddevice as sd
        print(sd.query_devices())
        return 0
    except (config_module.ConfigError, OSError, ValueError, wave.Error) as exc:
        # sounddevice raises ValueError for an unknown device name.
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
