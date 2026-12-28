"""Picks the listening, translating and speaking parts for the chosen service.

Provider packages are imported only when used, to keep memory low on the board.
"""

import os

from .config import Config, ConfigError
from .core import Translate, included_translation

_KEYS = {
    "azure": ("AZURE_SPEECH_KEY",),
    "soniox": ("SONIOX_API_KEY",),
    "soniox+claude": ("SONIOX_API_KEY", "ANTHROPIC_API_KEY"),
    "soniox+openai": ("SONIOX_API_KEY", "OPENAI_API_KEY"),
}


class ServiceError(Exception):
    pass


def _key(name: str) -> str:
    return os.environ.get(name, "").strip()


def missing_keys(config: Config) -> list[str]:
    return [name for name in _KEYS[config.service.name] if not _key(name)]


def check_keys(config: Config) -> None:
    missing = missing_keys(config)
    if missing:
        raise ConfigError(f"{config.service.name} needs {' and '.join(missing)} to be set")


def translates_separately(config: Config) -> bool:
    return "+" in config.service.name


def listener(config: Config, on_heard, on_error):
    if config.service.name == "azure":
        from .azure import Listener
        return Listener(config, _key("AZURE_SPEECH_KEY"), on_heard, on_error)
    from .soniox import Listener
    return Listener(config, _key("SONIOX_API_KEY"), on_heard, on_error,
                    translate=not translates_separately(config))


def synthesizer(config: Config):
    if config.service.name == "azure":
        from .azure import Synthesizer
        return Synthesizer(config, _key("AZURE_SPEECH_KEY"))
    from .soniox import Synthesizer
    return Synthesizer(_key("SONIOX_API_KEY"))


def translator(config: Config) -> Translate:
    if config.service.name == "soniox+claude":
        from .llm import ClaudeTranslator
        return ClaudeTranslator(_key("ANTHROPIC_API_KEY"), config.service.claude_model)
    if config.service.name == "soniox+openai":
        from .llm import OpenAITranslator
        return OpenAITranslator(_key("OPENAI_API_KEY"), config.service.openai_model)
    return included_translation
