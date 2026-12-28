# Design notes

**Cloud, not offline.** A board small enough to wear comfortably cannot run good Lithuanian
speech recognition. Published Lithuanian fine-tunes of Whisper *small* get roughly 1 word in 3
wrong, and *medium* roughly 1 in 5, and even *small* is too heavy for a Zero 2 W. An offline
version would need a much stronger computer (a phone or a mini PC in a bag) running recognition,
translation and speech models. `azure.py` is the only file it would replace.

**Azure Speech.** One stream does language detection and translation, so there are fewer network
round trips than with three separate services. Both languages are listed as automatically
detected inputs, and both have voices.

**Language decides direction.** One mic is enough, and there is no button to hold. The catch: if
a bystander speaks Slovak, that is also spoken aloud in Lithuanian. If this proves annoying, add
a second mic near the wearer's mouth and compare loudness.

**The mic closes while the loudspeaker talks.** Otherwise the device would hear its own Lithuanian
and translate it back to the wearer. The cost is that anything said over the loudspeaker is
missed. The earpiece does not close the mic, so it must not leak sound.

**Late translations are dropped.** After `max_age_seconds`, a sentence is more confusing than
useful.

**Errors end the program.** systemd restarts it cleanly after 5 seconds, which covers Wi-Fi
dropouts and unplugged devices with one mechanism.

## Unknowns to measure

- Delay from the end of a sentence to hearing the translation. Translation waits for the
  sentence to finish, so expect a noticeable pause.
- Language detection on very short phrases ("ne", "áno", "ačiū").
- Accuracy with chest-worn mic, street noise and clothing rustle.
- Battery life. Mute also stops the upload, so it saves power and cost.
- Cost. Audio is streamed all the time while listening, silence included. Check the current free
  allowance and hourly price on Azure's Speech pricing page.
