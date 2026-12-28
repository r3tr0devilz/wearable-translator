# wearable-translator

A small board worn on the body that translates between Lithuanian and Slovak, both ways:

| Who speaks | What happens |
|---|---|
| Someone nearby, in **Lithuanian** | The wearer hears **Slovak** in an earpiece |
| The wearer, in **Slovak** | A small loudspeaker says it in **Lithuanian** |

There is nothing to press between turns. The device detects which language it heard and picks
the direction from that. One button mutes it, and a light shows when it is listening.

**Status:** first version of the software. The logic is tested, but it has not yet been run
against the live translation service or on real hardware. Start with step 1 below.

## How it works

```
mic -> mute while loudspeaker plays -> Azure Speech (detect language + translate)
                                              |
                     Lithuanian heard --------+-------- Slovak heard
                            |                                |
                   Slovak voice, earpiece       Lithuanian voice, loudspeaker
```

The board is a Raspberry Pi Zero 2 W. It handles sound, and the translation runs in the cloud,
so it **needs internet**, for example a phone hotspot. [docs/design.md](docs/design.md) explains
why, and what an offline version would take.

## Step 1: try the translation on a laptop

No hardware needed. You need Python 3.11+ and an Azure **Speech** resource, which gives you a
key and a region.

```bash
python -m venv .venv && . .venv/bin/activate    # Windows: .venv\Scripts\activate
pip install -e ".[dev]"
export AZURE_SPEECH_KEY=...                      # PowerShell: $env:AZURE_SPEECH_KEY="..."
pytest

# Translate a recording and print who would hear what
ffmpeg -i phone-recording.m4a -ar 16000 -ac 1 -sample_fmt s16 clip.wav
wearable-translator file clip.wav

# Live, with the laptop's mic and speakers (Linux also needs: apt install libportaudio2)
wearable-translator run
```

The default region is `westeurope`. For another one, create a `config.toml` containing just:

```toml
[azure]
region = "your-region"
```

and add `-c config.toml` before the command name. On a laptop, use headphones: earpiece audio
played out loud is picked up by the mic and translated again.

Test with real Lithuanian and Slovak speakers, in a noisy place too, before buying parts.

## Step 2: build the board

Parts, wiring and Pi setup are in [docs/hardware.md](docs/hardware.md).

## Commands

| Command | Purpose |
|---|---|
| `run` | Start translating |
| `file clip.wav` | Translate a recording and print the result |
| `devices` | List audio devices |
| `tone earpiece` / `tone speaker` | Beep on one output to check wiring and volume |

To swap languages or voices, edit `[wearer]` and `[others]` in the config. Any two languages
that Azure supports for speech translation should work.

## Privacy

While the light is on, everything the mic picks up is sent to Microsoft Azure, including people
who are not part of the conversation. Tell people, and mute when you are not using it. Recording
and data protection rules (GDPR in both Lithuania and Slovakia) may apply. When muted, no audio
leaves the device. This program does not save audio or text.

Do not rely on it for medical, legal or emergency conversations.
