"""The device's behaviour, with no dependency on hardware or on a cloud service.

Others speak -> translate -> wearer's earpiece.
Wearer speaks -> translate -> loudspeaker.
The direction is chosen by which language was heard.
"""

import logging
import queue
import threading
import time
from collections import deque
from collections.abc import Callable
from dataclasses import dataclass, field, replace
from enum import Enum

from .config import Config, Person

log = logging.getLogger(__name__)


class Output(Enum):
    EARPIECE = "earpiece"
    SPEAKER = "speaker"


@dataclass(frozen=True)
class Heard:
    """One finished sentence. `translations` is keyed by language ('lt', 'sk') and
    is empty when translating is left to a separate service."""
    locale: str
    text: str
    translations: dict[str, str] = field(default_factory=dict)


@dataclass(frozen=True)
class Route:
    speaker: Person
    listener: Person
    output: Output


def route(heard: Heard, config: Config) -> Route | None:
    """Decide who should hear a sentence. None means nobody."""
    language = heard.locale.split("-")[0].lower()
    if not heard.text.strip():
        return None
    if language == config.others.language:
        return Route(config.others, config.wearer, Output.EARPIECE)
    if language == config.wearer.language:
        return Route(config.wearer, config.others, Output.SPEAKER)
    return None


# (sentence, where it goes, earlier sentences) -> translated text
Translate = Callable[[Heard, Route, tuple[Heard, ...]], str]
CONTEXT_SENTENCES = 6


def included_translation(heard: Heard, to: Route, earlier: tuple[Heard, ...]) -> str:
    """For services that translate while they listen."""
    return heard.translations.get(to.listener.language, "")


@dataclass(frozen=True)
class Line:
    """A sentence as shown in the app. It is sent again each time it changes."""
    id: int
    speaker: str  # "wearer" or "others"
    source: str
    target: str
    original: str
    time: float
    translation: str = ""
    # translating -> ready -> speaking -> done, or: failed, late, muted
    status: str = "translating"


class MicGate:
    """Replaces mic audio with silence while the loudspeaker is talking.

    Without this the device hears its own Lithuanian and translates it back
    into the wearer's ear.
    """

    def __init__(self, tail_seconds: float, clock: Callable[[], float] = time.monotonic):
        self._tail = tail_seconds
        self._clock = clock
        self._lock = threading.Lock()
        self._closed = False
        self._open_at = 0.0

    def close(self) -> None:
        with self._lock:
            self._closed = True

    def open(self) -> None:
        with self._lock:
            self._closed = False
            self._open_at = self._clock() + self._tail

    def filter(self, pcm: bytes) -> bytes:
        with self._lock:
            blocked = self._closed or self._clock() < self._open_at
        return bytes(len(pcm)) if blocked else pcm


Synthesize = Callable[[str, Person], bytes]
Play = Callable[[bytes, Output], None]


class Session:
    """Speaks replies in order. Each output has its own thread, so a sentence
    in the earpiece never delays one on the loudspeaker."""

    def __init__(self, config: Config, synthesize: Synthesize, play: Play,
                 translate: Translate = included_translation,
                 clock: Callable[[], float] = time.monotonic,
                 show: Callable[[Line], None] = lambda line: None):
        self.gate = MicGate(config.behaviour.echo_tail_seconds, clock)
        self._config = config
        self._synthesize = synthesize
        self._play = play
        self._translate = translate
        self._earlier: deque[Heard] = deque(maxlen=CONTEXT_SENTENCES)
        self._lock = threading.Lock()
        self._clock = clock
        self._show = show
        self._count = 0
        self._generation = 0
        self._queues: dict[Output, queue.Queue] = {o: queue.Queue() for o in Output}
        self._threads = [
            threading.Thread(target=self._work, args=(q,), name=o.value, daemon=True)
            for o, q in self._queues.items()
        ]
        for thread in self._threads:
            thread.start()

    def handle(self, heard: Heard) -> None:
        to = route(heard, self._config)
        if to is None:
            log.debug("ignored a sentence in %s", heard.locale)
            return
        with self._lock:
            self._count += 1
            ready = included_translation(heard, to, ()).strip()
            line = Line(self._count, "wearer" if to.output is Output.SPEAKER else "others",
                        to.speaker.language, to.listener.language, heard.text.strip(),
                        time.time(), ready, "ready" if ready else "translating")
            job = (self._clock(), self._generation, heard, to, tuple(self._earlier), line)
            self._earlier.append(heard)
        self._show(line)
        self._queues[to.output].put(job)

    def discard_pending(self) -> None:
        """Forget the conversation and anything not spoken yet (used when muting)."""
        with self._lock:
            self._generation += 1
            self._earlier.clear()

    def close(self) -> None:
        """Finish what is queued, then stop."""
        for q in self._queues.values():
            q.put(None)
        for thread in self._threads:
            thread.join()

    def _work(self, q: queue.Queue) -> None:
        while (item := q.get()) is not None:
            queued_at, generation, heard, to, earlier, line = item
            if generation != self._generation:
                self._show(replace(line, status="muted"))
                continue
            if self._clock() - queued_at > self._config.behaviour.max_age_seconds:
                log.warning("skipped a late translation for the %s", to.output.value)
                self._show(replace(line, status="late"))
                continue
            try:
                line = self._translate_line(heard, to, earlier, line)
                self._speak(line, to, generation)
            except Exception:
                # One failed sentence must not silence the device for good.
                self._show(replace(line, status="failed"))
                log.exception("could not speak through the %s", to.output.value)

    def _translate_line(self, heard: Heard, to: Route, earlier: tuple[Heard, ...],
                        line: Line) -> Line:
        text = self._translate(heard, to, earlier).strip()
        if not text:
            raise ValueError("the service returned no translation")
        return replace(line, translation=text, status="ready")

    def _speak(self, line: Line, to: Route, generation: int) -> None:
        self._show(line)
        pcm = b"" if generation != self._generation else self._synthesize(
            line.translation, to.listener)
        if generation != self._generation:  # muted while translating or synthesizing
            self._show(replace(line, status="muted"))
            return
        self._show(replace(line, status="speaking"))
        if to.output is not Output.SPEAKER:
            self._play(pcm, to.output)
        else:
            self.gate.close()
            try:
                self._play(pcm, to.output)
            finally:
                self.gate.open()
        self._show(replace(line, status="done"))
