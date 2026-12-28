"""Soniox: hears speech, detects its language, optionally translates, and synthesizes."""

import logging
import queue
import threading
from collections.abc import Callable, Iterable

from soniox import SonioxClient
from soniox.types import CreateTtsConfig, RealtimeSTTConfig, Token, TranslationConfig

from .audio import RATE
from .config import Config, Person
from .core import Heard

log = logging.getLogger(__name__)

STT_MODEL = "stt-rt-v6"
TTS_MODEL = "tts-rt-v2"


class Sentences:
    """Builds finished sentences from Soniox's stream of word pieces.

    Original and translated pieces arrive mixed together. "<end>" marks the end
    of an utterance, which can hold both languages if people talk back to back.
    """

    def __init__(self, languages: Iterable[str]):
        self._languages = tuple(languages)
        self._parts: list[dict] = []

    def add(self, tokens: Iterable[Token]) -> list[Heard]:
        done = []
        for token in tokens:
            if not token.is_final:  # may still change
                continue
            if token.text == "<end>":
                done += self.flush()
            elif token.text != "<fin>":
                self._add(token)
        return done

    def _add(self, token: Token) -> None:
        if token.translation_status == "translation":
            for part in reversed(self._parts):
                if part["language"] == token.source_language:
                    part["translation"] += token.text
                    return
            log.debug("translation without an original, dropped")
            return
        language = token.language or ""
        if not self._parts or self._parts[-1]["language"] != language:
            self._parts.append({"language": language, "text": "", "translation": ""})
        self._parts[-1]["text"] += token.text

    def flush(self) -> list[Heard]:
        parts, self._parts = self._parts, []
        return [Heard(p["language"], p["text"].strip(), self._translations(p))
                for p in parts if p["text"].strip()]

    def _translations(self, part: dict) -> dict[str, str]:
        if not part["translation"].strip():
            return {}
        return {language: part["translation"].strip()
                for language in self._languages if language != part["language"]}


class Listener:
    """Streams mic audio to Soniox and reports each finished sentence."""

    def __init__(self, config: Config, key: str, on_heard: Callable[[Heard], None],
                 on_error: Callable[[str], None], translate: bool):
        self._languages = (config.wearer.language, config.others.language)
        self._client = SonioxClient(api_key=key)
        self._on_heard = on_heard
        self._on_error = on_error
        self._stt = RealtimeSTTConfig(
            model=STT_MODEL, audio_format="pcm_s16le", sample_rate=RATE, num_channels=1,
            language_hints=list(self._languages), enable_language_identification=True,
            enable_endpoint_detection=True, enable_reconnect=True,
            translation=TranslationConfig(
                type="two_way", language_a=self._languages[0],
                language_b=self._languages[1]) if translate else None)
        self._run: _Run | None = None
        self.finished = threading.Event()

    def start(self) -> None:
        self.finished.clear()
        session = self._client.realtime.stt.connect(config=self._stt)
        session.__enter__()
        self._run = _Run(session, Sentences(self._languages), self._on_heard,
                         self._on_error, self.finished)

    def push(self, pcm: bytes) -> None:
        run = self._run
        if run is not None:
            run.audio.put(pcm)

    def end_of_audio(self) -> None:
        """No more audio is coming; `finished` is set once the rest is translated."""
        if self._run is not None:
            self._run.audio.put(None)

    def stop(self) -> None:
        """Stop sending audio. start() can be called again."""
        run, self._run = self._run, None
        if run is not None:
            run.stop()


class _Run:
    """One connection. Sending has its own thread, so a slow network never
    blocks the microphone."""

    def __init__(self, session, sentences: Sentences, on_heard, on_error, finished):
        self.audio: queue.Queue[bytes | None] = queue.Queue()
        self._session = session
        self._sentences = sentences
        self._on_heard = on_heard
        self._on_error = on_error
        self._finished = finished
        self._stopping = False
        self._ended = False
        self._sender = threading.Thread(target=self._send, name="soniox-send", daemon=True)
        self._receiver = threading.Thread(target=self._receive, name="soniox-receive",
                                          daemon=True)
        self._sender.start()
        self._receiver.start()

    def stop(self) -> None:
        self._stopping = True
        self.audio.put(None)
        self._session.close()
        self._sender.join(timeout=5)
        self._receiver.join(timeout=5)

    def _fail(self, message: str) -> None:
        if not self._stopping:
            self._on_error(message)

    def _send(self) -> None:
        try:
            while (pcm := self.audio.get()) is not None:
                if self._stopping:
                    return
                self._session.send_byte_chunk(pcm)
            if not self._stopping:
                self._ended = True
                self._session.finish()
        except Exception as exc:
            self._fail(f"Soniox: {exc}")

    def _receive(self) -> None:
        try:
            for event in self._session.receive_events():
                if event.error_code:
                    self._fail(f"Soniox error {event.error_code}: {event.error_message}")
                    return
                self._report(self._sentences.add(event.tokens))
                if event.finished:
                    break
            self._report(self._sentences.flush())
            if not self._ended:
                self._fail("Soniox closed the connection")
        except Exception as exc:
            self._fail(f"Soniox: {exc}")
        finally:
            self._finished.set()

    def _report(self, sentences: list[Heard]) -> None:
        if not self._stopping:
            for heard in sentences:
                self._on_heard(heard)


class Synthesizer:
    def __init__(self, key: str):
        self._client = SonioxClient(api_key=key, timeout_sec=15)

    def __call__(self, text: str, listener: Person) -> bytes:
        return self._client.tts.generate(
            text=text, voice=listener.soniox_voice, model=TTS_MODEL,
            language=listener.language,
            config=CreateTtsConfig(audio_format="pcm_s16le", sample_rate=RATE))
