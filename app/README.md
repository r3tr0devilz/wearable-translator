# Android app

Translates a conversation between two languages, live, on your phone. You hear the other person in
your earphones, in your language. They hear you from the phone's loudspeaker, in theirs. It starts
with Slovak and Lithuanian and works with about 60 languages.

**Status:** new. Tested with simulated services, simulated connections and an Android emulator, not
yet with real speech, real phones, real Wi-Fi or real Bluetooth.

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
- **Big button:** hold it while you talk and let go to hear the translation. To leave the mic on,
  swipe up while holding; tap to stop. It then keeps translating with the screen locked. The notification has
  Mute and Stop.
- **Turn their side:** turns the yellow half upside down, so someone sitting opposite you can read
  it while the phone lies between you. Tap "Turn it back" to undo it.
- **Chat:** the whole conversation, and a button to clear it.
- **Phones:** connects several phones, one for each person, with a QR code.
- **Settings:** your name, languages, voices, who translates (Soniox, Claude or OpenAI), keys and
  text size.

Best results come from holding the phone or laying it on the table. A pocket muffles the mic.

## Several phones

With a phone and earphones for each person, voices mix less: each phone listens only for its own
person's language, and translations go to the earphones instead of the loudspeaker.

**With a QR code.** Only the first phone needs a Soniox key.

1. The first phone opens **Phones** and taps **Start a room**. It shows a QR code.
2. The others use the same Wi-Fi, or the first phone's hotspot.
3. In the app they open **Phones**, tap **Scan a code** and pick their language. Without the app,
   the phone's own camera opens the download page from the same code. Install, then scan again.
4. To see who said what, everyone can enter **Your name** in Settings. Otherwise the phone's name is
   shown.
5. Everyone holds the big button to speak, or swipes up to leave the mic on. Muted phones still hear
   the others.

There is no server: the first phone runs the room, which ends when it closes the room or the app.
Some public Wi-Fi keeps phones apart. Use the first phone's hotspot there. Anyone who scans the code
can join and use the first phone's Soniox account, through temporary keys that expire after an hour,
never the real one. Every new room has a new code.

**With Bluetooth**, if there is no shared network: pair the phones once in Android's settings, then
in **Phones** tap **Use Bluetooth instead**. One phone waits and the others tap its name. Phones
without a key can use the first phone's account if it turns on **Share my Soniox account**.

Up to nine phones can share a room, fewer over Bluetooth. Everyone speaks one of the first phone's
two languages, and each phone needs internet.

If two people who speak the same language sit close together, both phones may hear both of them, so
a sentence can appear twice.

## Privacy


While listening, sound around you goes to Soniox, and the text also goes to Anthropic or OpenAI if
you choose them. Tell the people around you. The app keeps the conversation in memory only. Your
keys are encrypted on the phone and are left out of backups. With several phones, sentences also go to
the connected phones, encrypted, over your Wi-Fi or Bluetooth. The camera is only used to read a
room's code, and its pictures are never saved or sent.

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
| Several phones: what they tell each other, and the connections | `Room` `Wifi` `Bluetooth` |
| The QR code of a room | `Qr` `ScanActivity` |
| Settings and encrypted keys | `Store` |
| The screen, which also runs in a browser as a demo | `MainActivity` `Hub` `assets/ui/index.html` |

The font is [Onest](src/main/assets/ui/onest-license.txt), under the SIL Open Font License.
