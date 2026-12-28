"""The device's behaviour, with no dependency on hardware or on a cloud service.

Others speak -> translate -> wearer's earpiece.
Wearer speaks -> translate -> loudspeaker.
The direction is chosen by which language was heard.
"""

import logging
import queue
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from enum import Enum

from .config import Config, Person

log = logging.getLogger(__name__)


class Output(Enum):
    EARPIECE = "earpiece"
    SPEAKER = "speaker"


@dataclass(frozen=True)
class Heard:
    """One finished sentence, with its translations keyed by language ('lt', 'sk')."""
    locale: str
    text: str
    translations: dict[str, str]


@dataclass(frozen=True)
class Reply:
    text: str
    listener: Person
    output: Output


def route(heard: Heard, config: Config) -> Reply | None:
    """Decide who should hear a sentence. None means nobody."""
    language = heard.locale.split("-")[0].lower()
    if language == config.others.language:
        listener, output = config.wearer, Output.EARPIECE
    elif language == config.wearer.language:
        listener, output = config.others, Output.SPEAKER
    else:
        return None
    text = heard.translations.get(listener.language, "").strip()
    return Reply(text, listener, output) if text else None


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
                 clock: Callable[[], float] = time.monotonic):
        self.gate = MicGate(config.behaviour.echo_tail_seconds, clock)
        self._config = config
        self._synthesize = synthesize
        self._play = play
        self._clock = clock
        self._generation = 0
        self._queues: dict[Output, queue.Queue] = {o: queue.Queue() for o in Output}
        self._threads = [
            threading.Thread(target=self._work, args=(q,), name=o.value, daemon=True)
            for o, q in self._queues.items()
        ]
        for thread in self._threads:
            thread.start()

    def handle(self, heard: Heard) -> None:
        reply = route(heard, self._config)
        if reply is None:
            log.debug("ignored a sentence in %s", heard.locale)
            return
        self._queues[reply.output].put((self._clock(), self._generation, reply))

    def discard_pending(self) -> None:
        """Forget sentences that have not been spoken yet (used when muting)."""
        self._generation += 1

    def close(self) -> None:
        """Finish what is queued, then stop."""
        for q in self._queues.values():
            q.put(None)
        for thread in self._threads:
            thread.join()

    def _work(self, q: queue.Queue) -> None:
        while (item := q.get()) is not None:
            queued_at, generation, reply = item
            if generation != self._generation:
                continue
            if self._clock() - queued_at > self._config.behaviour.max_age_seconds:
                log.warning("skipped a late translation for the %s", reply.output.value)
                continue
            try:
                self._speak(reply, generation)
            except Exception:
                # One failed sentence must not silence the device for good.
                log.exception("could not speak through the %s", reply.output.value)

    def _speak(self, reply: Reply, generation: int) -> None:
        pcm = self._synthesize(reply.text, reply.listener)
        if generation != self._generation:  # muted while synthesizing
            return
        if reply.output is not Output.SPEAKER:
            self._play(pcm, reply.output)
            return
        self.gate.close()
        try:
            self._play(pcm, reply.output)
        finally:
            self.gate.open()
