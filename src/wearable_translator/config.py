"""Settings, read from a TOML file. API keys come only from the environment."""

import tomllib
from dataclasses import dataclass, field, fields
from pathlib import Path


class ConfigError(Exception):
    pass


SERVICES = ("azure", "soniox", "soniox+claude", "soniox+openai")


@dataclass(frozen=True)
class Service:
    name: str = "azure"
    claude_model: str = "claude-haiku-5-5"
    openai_model: str = "gpt-6-luna"


@dataclass(frozen=True)
class Azure:
    region: str = "westeurope"


@dataclass(frozen=True)
class Person:
    locale: str
    voice: str  # Azure voice name
    soniox_voice: str = "Adrian"

    @property
    def language(self) -> str:
        """'sk-SK' -> 'sk', the form used for translation targets."""
        return self.locale.split("-")[0].lower()


@dataclass(frozen=True)
class Audio:
    microphone: str | None = None
    earpiece: str | None = None
    speaker: str | None = None
    mic_gain: float = 1.0
    earpiece_volume: float = 0.3
    speaker_volume: float = 1.0


@dataclass(frozen=True)
class Behaviour:
    echo_tail_seconds: float = 0.4
    max_age_seconds: float = 12.0


@dataclass(frozen=True)
class Board:
    enabled: bool = False
    button_pin: int = 17
    led_pin: int = 27


@dataclass(frozen=True)
class App:
    enabled: bool = False
    port: int = 8080


@dataclass(frozen=True)
class Config:
    service: Service = field(default_factory=Service)
    azure: Azure = field(default_factory=Azure)
    wearer: Person = Person("sk-SK", "sk-SK-ViktoriaNeural")
    others: Person = Person("lt-LT", "lt-LT-OnaNeural")
    audio: Audio = field(default_factory=Audio)
    behaviour: Behaviour = field(default_factory=Behaviour)
    board: Board = field(default_factory=Board)
    app: App = field(default_factory=App)

    def __post_init__(self):
        if self.service.name not in SERVICES:
            raise ConfigError(f"service.name must be one of: {', '.join(SERVICES)}")
        if self.wearer.language == self.others.language:
            raise ConfigError("wearer and others must speak different languages")
        for name in ("earpiece_volume", "speaker_volume"):
            if not 0 <= getattr(self.audio, name) <= 1:
                raise ConfigError(f"audio.{name} must be between 0 and 1")


_SECTIONS = {
    "service": Service,
    "azure": Azure, "wearer": Person, "others": Person,
    "audio": Audio, "behaviour": Behaviour, "board": Board,
    "app": App,
}


def load(path: str | Path | None) -> Config:
    if path is None:
        return Config()
    try:
        data = tomllib.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, tomllib.TOMLDecodeError) as exc:
        raise ConfigError(f"cannot read {path}: {exc}") from exc

    sections = {}
    for name, values in data.items():
        cls = _SECTIONS.get(name)
        if cls is None or not isinstance(values, dict):
            raise ConfigError(f"unknown setting: {name}")
        unknown = set(values) - {f.name for f in fields(cls)}
        if unknown:
            raise ConfigError(f"unknown setting: {name}.{sorted(unknown)[0]}")
        try:
            sections[name] = cls(**values)
        except TypeError as exc:
            raise ConfigError(f"[{name}]: {exc}") from exc
    return Config(**sections)
