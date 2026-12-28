import threading
import wave
from pathlib import Path

import pytest

from wearable_translator import cli
from wearable_translator.audio import scale
from wearable_translator.config import Config, ConfigError, load
from wearable_translator.core import (
    Heard, MicGate, Output, Session, included_translation, route)

LT = Heard("lt-LT", "Laba diena", {"sk": "Dobrý deň", "lt": "Laba diena"})
SK = Heard("sk-SK", "Ďakujem", {"sk": "Ďakujem", "lt": "Ačiū"})


def test_lithuanian_goes_to_the_wearer_in_slovak():
    to = route(LT, Config())
    assert (to.listener.language, to.output) == ("sk", Output.EARPIECE)
    assert included_translation(LT, to, ()) == "Dobrý deň"


def test_slovak_goes_to_the_loudspeaker_in_lithuanian():
    to = route(SK, Config())
    assert (to.listener.language, to.output) == ("lt", Output.SPEAKER)
    assert included_translation(SK, to, ()) == "Ačiū"


@pytest.mark.parametrize("heard", [Heard("pl-PL", "x"), Heard("", "x"), Heard("lt", " ")])
def test_other_languages_and_empty_sentences_go_nowhere(heard):
    assert route(heard, Config()) is None


def test_missing_translation_is_not_spoken():
    played = []
    session = Session(Config(), lambda text, who: b"x", lambda *a: played.append(a))
    session.handle(Heard("lt-LT", "x", {"sk": " "}))
    session.close()
    assert played == []


def test_translator_gets_earlier_sentences_until_muted():
    seen = []

    def translate(heard, to, earlier):
        seen.append([h.text for h in earlier])
        return "x"

    session = Session(Config(), lambda text, who: b"x", lambda *a: None, translate)
    for i in range(8):
        session.handle(Heard("lt", str(i)))
    session.discard_pending()
    session.handle(Heard("lt", "after mute"))
    session.close()
    assert seen[-1] == []
    assert all(len(s) <= 6 for s in seen)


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

    session = Session(Config(), lambda text, who: text.encode(), play, clock=lambda: now[0])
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

    session = Session(Config(), lambda text, who: text.encode(), play, clock=clock)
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
    device.on_heard(LT)
    device.toggle()
    device.on_heard(LT)  # a straggler from the service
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
    "[service]\nname = 'other'",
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
