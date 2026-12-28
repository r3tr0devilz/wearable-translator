"""Microphone and playback. All audio is 16 kHz, 16-bit, mono."""

import sys
from array import array
from collections.abc import Callable

from .config import Audio
from .core import Output

RATE = 16_000
CHUNK_FRAMES = RATE // 20  # 50 ms


def scale(pcm: bytes, factor: float) -> bytes:
    """Change volume, clipping instead of wrapping around."""
    if factor == 1.0:
        return pcm
    samples = array("h", pcm)
    if sys.byteorder == "big":
        samples.byteswap()
    out = array("h", (max(-32768, min(32767, int(s * factor))) for s in samples))
    if sys.byteorder == "big":
        out.byteswap()
    return out.tobytes()


def open_microphone(settings: Audio, on_audio: Callable[[bytes], None]):
    import sounddevice as sd

    def callback(data, frames, time_info, status):
        on_audio(scale(bytes(data), settings.mic_gain))

    return sd.RawInputStream(
        samplerate=RATE, channels=1, dtype="int16", blocksize=CHUNK_FRAMES,
        device=settings.microphone, callback=callback)


class Player:
    def __init__(self, settings: Audio):
        self._target = {
            Output.EARPIECE: (settings.earpiece, settings.earpiece_volume),
            Output.SPEAKER: (settings.speaker, settings.speaker_volume),
        }

    def __call__(self, pcm: bytes, output: Output) -> None:
        """Play to the end, then return."""
        import sounddevice as sd

        device, volume = self._target[output]
        with sd.RawOutputStream(
                samplerate=RATE, channels=1, dtype="int16", device=device) as stream:
            stream.write(scale(pcm, volume))
            stream.stop()  # waits for the buffer to drain
