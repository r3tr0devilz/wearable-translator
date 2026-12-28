package dev.wearabletranslator;

import java.util.Set;

/** Everything one listening session needs to know. "me" is the person with the earphones. */
record Config(String me, String others, String service, String myVoice, String theirVoice,
              boolean speakerForMe, String sonioxKey, String claudeKey, String openaiKey) {

    static final Set<String> SERVICES = Set.of("soniox", "soniox+claude", "soniox+openai");

    /** Claude or OpenAI translates the text that Soniox heard. */
    boolean separateTranslation() {
        return !service.equals("soniox");
    }

    /** For a phone that borrows its Soniox key from the host. */
    Config borrowing() {
        return new Config(me, others, "soniox", myVoice, theirVoice, speakerForMe, "", "", "");
    }

    /** What is missing before this can run, or null. */
    String problem() {
        if (me.equals(others)) return "Pick two different languages";
        if (sonioxKey.isEmpty()) return "Add your Soniox key in Settings";
        if (service.equals("soniox+claude") && claudeKey.isEmpty()) return "Add your Claude key in Settings";
        if (service.equals("soniox+openai") && openaiKey.isEmpty()) return "Add your OpenAI key in Settings";
        return null;
    }
}
