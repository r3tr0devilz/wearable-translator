# Android app

Translates a conversation between two languages, live, on your phone. You hear the other person in
your earphones, in your language. They hear you from the phone's loudspeaker, in theirs. It starts
with Slovak and Lithuanian and works with about 60 languages.

**Status:** new. Tested with simulated services and on an Android emulator, not yet with real
speech or a real phone.

## Install

You need Android 8 or newer.

1. On the phone, open the [Releases page](https://github.com/r3tr0devilz/wearable-translator/releases)
   and download `translator.apk` from the newest one.
2. Open it. Android asks you to allow installs from your browser the first time.
3. In the app, open Settings and paste your [Soniox](https://console.soniox.com) key.

To look around without a key, use "Play a sample" in Settings.

**Updates:** unless you [set up signing](#signing), every build is signed with a different key.
Android then refuses to install over the old one, so uninstall it first and enter your keys again.

## Use it

- **Yellow half:** the other person. **Blue half:** you. Tap a language name to change it.
- **Big button:** start and mute. It keeps translating with the screen locked. The notification has
  Mute and Stop.
- **Turn their side:** turns the yellow half upside down, so someone sitting opposite you can read
  it while the phone lies between you. Tap "Turn it back" to undo it.
- **Speech bubble:** the whole conversation as a chat.
- **Settings:** keys, who translates (Soniox, Claude or OpenAI), voices and text size.

Best results come from holding the phone or laying it on the table. A pocket muffles the mic.

## Privacy

While listening, sound around you goes to Soniox, and the text also goes to Anthropic or OpenAI if
you choose them. Tell the people around you. The app keeps the conversation in memory only. Your
keys are encrypted on the phone and are left out of backups.

## Signing

Do this once on a computer with Java, and keep the file safe. Without it you cannot update the app
in place.

```bash
keytool -genkeypair -keystore signing.jks -alias translator -keyalg RSA -validity 10000 -dname CN=translator
base64 -w0 signing.jks        # on a Mac: base64 -i signing.jks
```

In the repository's Settings, under Secrets and variables, Actions, add `SIGNING_KEYSTORE_BASE64`
with that output and `SIGNING_PASSWORD` with the password you chose.

## Development

Open this folder in Android Studio, or with the Android SDK installed:

```bash
./gradlew testReleaseUnitTest lintRelease assembleRelease
./gradlew connectedDebugAndroidTest      # needs a phone or emulator
```

| Part | Files |
|---|---|
| Speech, translation and the order of things. Plain Java, tested without Android | `Listener` `Sentences` `Voice` `TextTranslator` `Conversation` |
| Microphone, earphones and loudspeaker | `Sound` |
| Keeps working with the screen locked | `TranslatorService` |
| Settings and encrypted keys | `Store` |
| The screen, which also runs in a browser as a demo | `MainActivity` `Hub` `assets/ui/index.html` |

The font is [Onest](src/main/assets/ui/onest-license.txt), under the SIL Open Font License.
