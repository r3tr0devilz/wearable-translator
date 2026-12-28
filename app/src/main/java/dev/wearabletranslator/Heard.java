package dev.wearabletranslator;

/** Something a person said. `translation` is empty when it has not been translated yet. */
record Heard(String language, String text, String translation) {}
