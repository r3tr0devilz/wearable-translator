package dev.wearabletranslator;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Builds sentences from Soniox's stream of word pieces. Original and translated pieces arrive
 * mixed together, and pieces that are not final may still change. "<end>" marks the end of an
 * utterance, which can hold both languages if people talk back to back.
 */
final class Sentences {
    private static final class Part {
        final String language;
        final StringBuilder text = new StringBuilder();
        final StringBuilder translation = new StringBuilder();

        Part(String language) {
            this.language = language;
        }

        Part copy() {
            Part p = new Part(language);
            p.text.append(text);
            p.translation.append(translation);
            return p;
        }
    }

    private List<Part> parts = new ArrayList<>();
    private List<Heard> live = List.of();

    /** Returns the sentences these pieces finished. */
    List<Heard> add(JSONArray tokens) {
        List<Heard> done = new ArrayList<>();
        List<JSONObject> unsure = new ArrayList<>();
        for (int i = 0; i < tokens.length(); i++) {
            JSONObject token = tokens.optJSONObject(i);
            if (token == null) continue;
            String text = token.optString("text");
            if (!token.optBoolean("is_final")) unsure.add(token);
            else if (text.equals("<end>")) done.addAll(flush());
            else if (!text.equals("<fin>")) add(parts, token);
        }
        List<Part> preview = new ArrayList<>();
        for (Part p : parts) preview.add(p.copy());
        for (JSONObject token : unsure) add(preview, token);
        live = heard(preview);
        return done;
    }

    /** What is being said right now, including words that may still change. */
    List<Heard> live() {
        return live;
    }

    List<Heard> flush() {
        List<Heard> done = heard(parts);
        parts = new ArrayList<>();
        live = List.of();
        return done;
    }

    private static void add(List<Part> parts, JSONObject token) {
        String text = token.optString("text");
        if (token.optString("translation_status").equals("translation")) {
            String source = token.optString("source_language");
            for (int i = parts.size() - 1; i >= 0; i--) {
                if (parts.get(i).language.equals(source)) {
                    parts.get(i).translation.append(text);
                    return;
                }
            }
            return;  // a translation without an original
        }
        String language = token.isNull("language") ? "" : token.optString("language");
        if (parts.isEmpty() || !parts.get(parts.size() - 1).language.equals(language)) {
            parts.add(new Part(language));
        }
        parts.get(parts.size() - 1).text.append(text);
    }

    private static List<Heard> heard(List<Part> parts) {
        List<Heard> result = new ArrayList<>();
        for (Part p : parts) {
            String text = p.text.toString().trim();
            if (!text.isEmpty()) result.add(new Heard(p.language, text, p.translation.toString().trim()));
        }
        return result;
    }
}
