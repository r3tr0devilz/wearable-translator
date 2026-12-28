# Design notes

**Cloud, not offline.** A board small enough to wear comfortably cannot run good Lithuanian
speech recognition. Published Lithuanian fine-tunes of Whisper *small* get roughly 1 word in 3
wrong, and *medium* roughly 1 in 5, and even *small* is too heavy for a Zero 2 W. An offline
version would need a much stronger computer (a phone or a mini PC in a bag) running recognition,
translation and speech models. It would be one more
entry in `services.py`.

**Four interchangeable services.** `azure` and `soniox` detect the language and translate in one
stream, so there are fewer network round trips. `soniox+claude` and `soniox+openai` use Soniox
only to listen and speak, and translate in a separate step that sees earlier sentences. Since
those share Soniox's recognition, they cannot fix badly misheard speech. `services.py` puts the
parts together. Which one is best for Lithuanian and Slovak is not known yet: use `compare` with
real recordings and have native speakers judge.

**Claude and OpenAI run in their fastest settings** (small model, little or no reasoning), and an
answer that takes over 8 seconds is retried once, then dropped. The prompt tells them to translate
questions, not answer them. This needs checking on real conversations.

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
- How long Soniox waits before deciding a sentence is over (up to 2 seconds by default). Its
  `max_endpoint_delay_ms` setting can shorten this, at the risk of splitting sentences.
- Accuracy with chest-worn mic, street noise and clothing rustle.
- Battery life. Mute also stops the upload, so it saves power and cost.
- Cost. Audio is streamed all the time while listening, silence included. Check the current
  prices of the service you use.
