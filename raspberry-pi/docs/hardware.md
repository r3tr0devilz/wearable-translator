# Building the board

## Parts

| Part | Notes |
|---|---|
| Raspberry Pi Zero 2 W, with header | The original Zero will not work: a 64-bit system is required |
| microSD card, 16 GB+ | |
| INMP441 I2S microphone module | |
| MAX98357A I2S amplifier module | |
| Small speaker, 4-8 ohm, 2-3 W | In a closed box it is much louder |
| USB audio adapter + micro-USB OTG adapter | For the earpiece |
| Wired single-ear earphone | Leaves the other ear free. Wired avoids Bluetooth delay |
| Push button, LED, 330 ohm resistor | Mute, and "listening" light |
| USB power bank, about 5000 mAh | Safer than wiring a bare lithium cell. Some switch off at low load: test yours |

## Wiring

Do this with the power off. "Pin" is the physical position on the 40-pin header.

| Module | Connection | Pi |
|---|---|---|
| INMP441 | VDD | 3.3 V (pin 1). **Not 5 V** |
| | GND | GND (pin 6) |
| | L/R | GND (selects the left slot) |
| | SCK | GPIO18 (pin 12) |
| | WS | GPIO19 (pin 35) |
| | SD | GPIO20 (pin 38) |
| MAX98357A | VIN | 5 V (pin 2) |
| | GND | GND (pin 14) |
| | BCLK | GPIO18 (pin 12), shared with the mic |
| | LRC | GPIO19 (pin 35), shared with the mic |
| | DIN | GPIO21 (pin 40) |
| | speaker + / - | Speaker only. Never connect either one to GND |
| Button | one side / other side | GPIO17 (pin 11) / GND (pin 9) |
| LED | long leg, through 330 ohm / short leg | GPIO27 (pin 13) / GND (pin 20) |

Leave GPIO16 free, because the sound driver uses it. The USB audio adapter goes in the port
marked **USB**, and power goes in **PWR IN**.

## Wearing it

- Put the mic high on the chest, facing out, not under cloth.
- Put the loudspeaker lower down and facing away from the mic.
- Give the case air holes. Do not seal the Pi in or wear it against skin.

## Setup

1. Flash **Raspberry Pi OS Lite (64-bit)**. In Raspberry Pi Imager set the user to `pi`, enable
   SSH, and enter your phone hotspot's Wi-Fi details.
2. Add these lines to the end of `/boot/firmware/config.txt`, then reboot:

   ```
   dtparam=i2s=on
   dtoverlay=googlevoicehat-soundcard
   ```

3. Install:

   ```bash
   sudo apt update
   sudo apt install -y git python3-venv python3-gpiozero python3-lgpio libportaudio2 alsa-utils
   git clone https://github.com/r3tr0devilz/wearable-translator && cd wearable-translator/raspberry-pi
   python3 -m venv --system-site-packages .venv
   .venv/bin/pip install -e .
   cp config.example.toml config.toml      # choose the service
   arecord -l && aplay -l                  # note the card names
   sudo cp deploy/asound.conf /etc/        # edit it if the card names differ
   ```

4. Check each part **with the earphone out of your ear**, then lower or raise
   `earpiece_volume`:

   ```bash
   arecord -D wt_mic -f S16_LE -r 16000 -c 1 -d 5 test.wav   # quiet is normal, see mic_gain
   .venv/bin/wearable-translator -c config.toml tone speaker
   .venv/bin/wearable-translator -c config.toml tone earpiece
   ```

5. Store the keys and start on boot:

   ```bash
   sudo install -m 600 /dev/null /etc/wearable-translator.env
   sudo nano /etc/wearable-translator.env     # one line per key, e.g. SONIOX_API_KEY=your-key
                                               # and TRANSLATOR_APP_CODE=a-code-you-choose
   sudo cp deploy/wearable-translator.service /etc/systemd/system/
   sudo systemctl enable --now wearable-translator
   journalctl -u wearable-translator -f
   ```

## If something is wrong

| Problem | Check |
|---|---|
| No I2S card in `arecord -l` | The two config.txt lines, then reboot |
| Recording is pure silence | INMP441 L/R must go to GND; SD to GPIO20 |
| Speech is not recognized | Raise `mic_gain`. If it sounds distorted, lower it |
| It answers itself | Raise `echo_tail_seconds`, or lower the earpiece volume |
| Pi reboots when the speaker plays | Weak power: better cable or power bank, or lower `speaker_volume` |
