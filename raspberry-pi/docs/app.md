# The phone app

## Open it

1. Choose an access code of 6 or more characters and set it as `TRANSLATOR_APP_CODE`, next to
   your service keys. Without one, a new random code is written to the log at every start.
2. Turn the app on with `enabled = true` under `[app]` in the config, or with `run --app`.
3. Put the phone and the board on the same network. The phone's own hotspot works.
4. Open the address from the log, such as `http://192.168.43.20:8080`, and enter the code:

   ```bash
   journalctl -u wearable-translator | grep "app: open"
   ```

Use "Add to Home screen" in the phone's browser to open it like an app. The address can change
when the board reconnects.

## Use it

- **Language switch, top left:** the large text is always in this language, whoever spoke. Switch
  it when you hand the phone to the other person.
- **Yellow, on the left:** the people around the wearer. **Blue, on the right:** the wearer.
- **Aa:** three text sizes. **Bin:** clear the conversation, tap twice.
- **Mute / Listen:** the same as the button on the board. When muted, no sound is sent.
- A sentence that was not spoken aloud says why: failed, too late, or muted.

## Security

Anyone with the code can read the conversation and turn the microphone on, so choose one that is
hard to guess. The page uses plain HTTP, so use it only on a network you trust, such as your own
password-protected hotspot, never public Wi-Fi. To sign out every phone, change the code and
restart.

## Design

One file, `src/wearable_translator/app.html`, with no build step and nothing loaded from the
internet. The layout borrows ideas from real apps found with Lazyweb: a side for each speaker
with both languages together (Falou), a bright translation with a quieter original (Capy), and the
microphone control in thumb reach (Otter, Meta AI).
