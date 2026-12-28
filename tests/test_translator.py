import threading
import wave
from pathlib import Path

import pytest

from wearable_translator import cli
from wearable_translator.audio import scale
from wearable_translator.config import Config, ConfigError, load
from wearable_translator.core import Heard, MicGate, Output, Session, route

LT = Heard("lt-LT", "Laba diena", {"sk": "Dobrý deň", "lt": "Laba diena"})
SK = Heard("sk-SK", "Ďakujem", {"sk": "Ďakujem", "lt": "Ačiū"})


def test_lithuanian_goes_to_the_wearer_in_slovak():
    reply = route(LT, Config())
    assert (reply.text, reply.output) == ("Dobrý deň", Output.EARPIECE)
    assert reply.listener.voice.startswith("sk-SK")


def test_slovak_goes_to_the_loudspeaker_in_lithuanian():
    reply = route(SK, Config())
    assert (reply.text, reply.output) == ("Ačiū", Output.SPEAKER)
    assert reply.listener.voice.startswith("lt-LT")


@pytest.mark.parametrize("heard", [
    Heard("pl-PL", "x", {"sk": "a", "lt": "b"}),
    Heard("", "x", {"sk": "a", "lt": "b"}),
    Heard("lt-LT", "x", {"sk": " "}),
])
def test_nothing_is_said_for_other_languages_or_empty_translations(heard):
    assert route(heard, Config()) is None


def test_gate_stays_shut_for_the_echo_tail():
    now = [10.0]
    gate = MicGate(0.4, lambda: now[0])
    assert gate.filter(b"\1\2") == b"\1\2"
    gate.close()
    assert gate.filter(b"\1\2") == b"\0\0"
    gate.open()
    now[0] += 0.3
    assert gate.filter(b"\1\2") == b"\0\0"
    now[0] += 0.2
    assert gate.filter(b"\1\2") == b"\1\2"


def test_mic_is_silenced_only_while_the_loudspeaker_plays():
    during = {}

    def play(pcm, output):
        during[output] = session.gate.filter(b"\1\1")

    session = Session(Config(), lambda text, who: text.encode(), play)
    session.handle(LT)
    session._queues[Output.EARPIECE].put(None)
    session._threads[0].join()
    session.handle(SK)
    session.close()
    assert during == {Output.EARPIECE: b"\1\1", Output.SPEAKER: b"\0\0"}


def test_one_failure_does_not_stop_later_sentences_or_leave_the_mic_shut():
    now = [0.0]
    played = []

    def play(pcm, output):
        if not played:
            played.append("failed")
            raise OSError("unplugged")
        played.append(pcm.decode())

    session = Session(Config(), lambda text, who: text.encode(), play, lambda: now[0])
    session.handle(SK)
    session.handle(SK)
    session.close()
    now[0] += 1
    assert played == ["failed", "Ačiū"]
    assert session.gate.filter(b"\1\1") == b"\1\1"


def _blocked_session(clock=lambda: 0.0):
    """A session whose first sentence is held in playback until `release` is set."""
    started, release, played = threading.Event(), threading.Event(), []

    def play(pcm, output):
        played.append(pcm)
        started.set()
        release.wait(5)

    session = Session(Config(), lambda text, who: text.encode(), play, clock)
    session.handle(LT)
    assert started.wait(5)
    return session, release, played


def test_late_translations_are_skipped():
    now = [0.0]
    session, release, played = _blocked_session(lambda: now[0])
    session.handle(LT)
    now[0] = 60.0
    release.set()
    session.close()
    assert len(played) == 1


def test_muting_drops_waiting_sentences_and_sends_no_audio():
    session, release, played = _blocked_session()
    sent, calls, led = [], [], []

    class Listener:
        def start(self): calls.append("start")
        def stop(self): calls.append("stop")
        def push(self, pcm): sent.append(pcm)

    device = cli.Device(Listener(), session, led.append)
    device.toggle()
    device.on_audio(b"\1\1")
    session.handle(LT)
    device.toggle()
    device.on_audio(b"\2\2")
    release.set()
    session.close()
    assert calls == ["start", "stop"]
    assert led == [True, False]
    assert sent == [b"\1\1"]
    assert len(played) == 1


def test_scale_clips():
    loud = (30000).to_bytes(2, "little", signed=True)
    assert int.from_bytes(scale(loud, 8), "little", signed=True) == 32767
    assert scale(loud, 1.0) == loud


def test_example_config_loads():
    config = load(Path(__file__).parent.parent / "config.example.toml")
    assert (config.wearer.language, config.others.language) == ("sk", "lt")
    assert config.board.enabled


@pytest.mark.parametrize("text", [
    "[audio]\nmic_gian = 2.0",
    "[nonsense]\nx = 1",
    "[wearer]\nlocale = 'sk-SK'",
    "[audio]\nearpiece_volume = 3.0",
    "[wearer]\nlocale = 'lt-LT'\nvoice = 'lt-LT-OnaNeural'",
])
def test_bad_config_is_rejected(tmp_path, text):
    path = tmp_path / "c.toml"
    path.write_text(text)
    with pytest.raises(ConfigError):
        load(path)


def test_missing_key_and_wrong_wav_give_clear_errors(tmp_path, monkeypatch, capsys):
    monkeypatch.delenv("AZURE_SPEECH_KEY", raising=False)
    assert cli.main(["run"]) == 2
    assert "AZURE_SPEECH_KEY" in capsys.readouterr().err
    path = tmp_path / "a.wav"
    with wave.open(str(path), "wb") as wav:
        wav.setparams((2, 2, 44100, 0, "NONE", ""))
        wav.writeframes(b"\0" * 400)
    assert cli.main(["file", str(path)]) == 2
    assert "ffmpeg" in capsys.readouterr().err


def test_azure_sdk_accepts_our_setup():
    """Builds the real SDK objects offline; nothing is sent."""
    pytest.importorskip("azure.cognitiveservices.speech")
    from wearable_translator.azure import Synthesizer
    Synthesizer(Config(), "0" * 32)
