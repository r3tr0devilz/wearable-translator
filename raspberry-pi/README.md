# Raspberry Pi version

A small board worn on the body that translates between Lithuanian and Slovak, both ways:

| Who speaks | What happens |
|---|---|
| Someone nearby, in **Lithuanian** | The wearer hears **Slovak** in an earpiece |
| The wearer, in **Slovak** | A small loudspeaker says it in **Lithuanian** |

There is nothing to press between turns. The device detects which language it heard and picks
the direction from that. One button mutes it, and a light shows when it is listening.

**Status:** first version of the software. The logic is tested, but it has not yet been run
against the live translation services or on real hardware. Start with step 1 below.

## How it works

```
mic -> mute while loudspeaker plays -> cloud service (detect language + translate)
                                              |
                     Lithuanian heard --------+-------- Slovak heard
                            |                                |
                   Slovak voice, earpiece       Lithuanian voice, loudspeaker
```

The board is a Raspberry Pi Zero 2 W. It handles sound, and the translation runs in the cloud,
so it **needs internet**, for example a phone hotspot. [docs/design.md](docs/design.md) explains
why, and what an offline version would take.

## The app

See the conversation live on your phone, with the translation in large text and the original
underneath. There is nothing to install: the board serves it as a web page. Try it with a sample
conversation, without any keys or hardware:

```bash
wearable-translator demo        # then open http://localhost:8080
```

[docs/app.md](docs/app.md) covers using it with the real device.

## Services

Pick one with `name` under `[service]` in the config, or with `-s` on the command line.

| Service | Listens and speaks | Translates | Keys to set |
|---|---|---|---|
| `azure` (default) | Azure | Azure | `AZURE_SPEECH_KEY` |
| `soniox` | Soniox | Soniox | `SONIOX_API_KEY` |
| `soniox+claude` | Soniox | Claude | `SONIOX_API_KEY`, `ANTHROPIC_API_KEY` |
| `soniox+openai` | Soniox | OpenAI | `SONIOX_API_KEY`, `OPENAI_API_KEY` |

The last two see the previous six sentences, which can help with names and formal or informal
address, but they add a step to every sentence. All of them are paid per use. Check each
provider's current prices and free allowance, and set a spending limit where there is one.

## Step 1: try the translation on a laptop

No hardware needed. You need Python 3.11+ (not 3.13.6, which has a bug that hangs Soniox) and
the keys for at least one service. For Azure, create a **Speech** resource, which gives you a key
and a region.

```bash
cd raspberry-pi                                  # from the top of the repository
python -m venv .venv && . .venv/bin/activate    # Windows: .venv\Scripts\activate
pip install -e ".[dev]"
export SONIOX_API_KEY=...                        # PowerShell: $env:SONIOX_API_KEY="..."
pytest

# Turn a phone recording into the right format
ffmpeg -i phone-recording.m4a -ar 16000 -ac 1 -sample_fmt s16 clip.wav

# Run it through every service you have keys for, side by side
wearable-translator compare clip.wav

# Live, with the laptop's mic and speakers (Linux also needs: apt install libportaudio2)
wearable-translator -s soniox run
```

Recordings are sent at normal speed, so a one-minute clip takes about a minute. `compare` sends
the clip to each service separately, so each one bills for it.

The default Azure region is `westeurope`. For another one, create a `config.toml` containing just:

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
| `run` | Start translating (`run --app` also turns the app on) |
| `demo` | Try the app with a sample conversation |
| `file clip.wav` | Translate a recording and print the result |
| `compare clip.wav` | The same, with every service that has its keys set |
| `devices` | List audio devices |
| `tone earpiece` / `tone speaker` | Beep on one output to check wiring and volume |

To swap languages or voices, edit `[wearer]` and `[others]` in the config. Any two languages
that your chosen service supports should work.

## Privacy

While the light is on, everything the mic picks up is sent to the service you chose (Microsoft or
Soniox), including people who are not part of the conversation. With `soniox+claude` or
`soniox+openai`, the text also goes to Anthropic or OpenAI. Tell people, and mute when you are not using it. Recording
and data protection rules (GDPR in both Lithuania and Slovakia) may apply. When muted, no audio
leaves the device. This program does not save audio or text to disk. The app keeps
the last 200 sentences in memory until you clear them or the program stops.

Do not rely on it for medical, legal or emergency conversations.
