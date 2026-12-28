"""Azure Speech: hears speech, detects its language, translates, and synthesizes."""

import logging
import threading
from collections.abc import Callable

import azure.cognitiveservices.speech as speechsdk

from .config import Config, Person
from .core import Heard

log = logging.getLogger(__name__)


class Listener:
    """Streams mic audio to Azure and reports each finished sentence."""

    def __init__(self, config: Config, key: str, on_heard: Callable[[Heard], None],
                 on_error: Callable[[str], None]):
        self._config = config
        self._key = key
        self._on_heard = on_heard
        self._on_error = on_error
        self._stream = None
        self._recognizer = None
        self.finished = threading.Event()

    def start(self) -> None:
        # Detecting the language of every sentence, not just the first,
        # needs the v2 endpoint and "Continuous" mode.
        translation = speechsdk.translation.SpeechTranslationConfig(
            subscription=self._key,
            endpoint=f"wss://{self._config.azure.region}"
                     ".stt.speech.microsoft.com/speech/universal/v2")
        translation.set_property(
            speechsdk.PropertyId.SpeechServiceConnection_LanguageIdMode, "Continuous")
        people = (self._config.wearer, self._config.others)
        for person in people:
            translation.add_target_language(person.language)

        self.finished.clear()
        stream = speechsdk.audio.PushAudioInputStream()  # default: 16 kHz 16-bit mono
        recognizer = speechsdk.translation.TranslationRecognizer(
            translation_config=translation,
            audio_config=speechsdk.audio.AudioConfig(stream=stream),
            auto_detect_source_language_config=
            speechsdk.languageconfig.AutoDetectSourceLanguageConfig(
                languages=[p.locale for p in people]))
        recognizer.recognized.connect(self._recognized)
        recognizer.canceled.connect(self._canceled)
        recognizer.session_stopped.connect(lambda _: self.finished.set())
        recognizer.start_continuous_recognition_async().get()
        self._recognizer = recognizer
        self._stream = stream

    def push(self, pcm: bytes) -> None:
        stream = self._stream
        if stream is not None:
            stream.write(pcm)

    def end_of_audio(self) -> None:
        """No more audio is coming; `finished` is set once the rest is translated."""
        if self._stream is not None:
            self._stream.close()

    def stop(self) -> None:
        """Stop sending audio. start() can be called again."""
        stream, self._stream = self._stream, None
        recognizer, self._recognizer = self._recognizer, None
        if recognizer is not None:
            recognizer.stop_continuous_recognition_async().get()
        if stream is not None:
            stream.close()

    def _recognized(self, event) -> None:
        result = event.result
        if result.reason != speechsdk.ResultReason.TranslatedSpeech or not result.text:
            return
        locale = result.properties.get(
            speechsdk.PropertyId.SpeechServiceConnection_AutoDetectSourceLanguageResult, "")
        self._on_heard(Heard(locale, result.text, dict(result.translations)))

    def _canceled(self, event) -> None:
        details = event.cancellation_details
        if details.reason == speechsdk.CancellationReason.Error:
            self._on_error(details.error_details)
        self.finished.set()


class Synthesizer:
    def __init__(self, config: Config, key: str):
        self._by_voice = {}
        for person in (config.wearer, config.others):
            speech = speechsdk.SpeechConfig(subscription=key, region=config.azure.region)
            speech.speech_synthesis_voice_name = person.voice
            speech.set_speech_synthesis_output_format(
                speechsdk.SpeechSynthesisOutputFormat.Raw16Khz16BitMonoPcm)
            self._by_voice[person.voice] = speechsdk.SpeechSynthesizer(
                speech_config=speech, audio_config=None)

    def __call__(self, text: str, listener: Person) -> bytes:
        result = self._by_voice[listener.voice].speak_text_async(text).get()
        if result.reason != speechsdk.ResultReason.SynthesizingAudioCompleted:
            details = result.cancellation_details
            raise RuntimeError(f"speech synthesis failed: {details.error_details}")
        return result.audio_data
