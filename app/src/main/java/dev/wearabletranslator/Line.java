package dev.wearabletranslator;

import org.json.JSONException;
import org.json.JSONObject;

/** A sentence as shown on screen, sent again each time it changes. `from` names another phone. */
record Line(int id, boolean mine, String from, String source, String target, String original,
            String translation, Status status) {

    enum Status { TRANSLATING, READY, SPEAKING, DONE, FAILED, LATE, MUTED }

    Line with(Status next) {
        return new Line(id, mine, from, source, target, original, translation, next);
    }

    Line translated(String text) {
        return new Line(id, mine, from, source, target, original, text, Status.READY);
    }

    JSONObject json() {
        try {
            return new JSONObject().put("id", id).put("mine", mine).put("from", from).put("source", source)
                    .put("target", target).put("original", original)
                    .put("translation", translation).put("status", status.name().toLowerCase(java.util.Locale.ROOT));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
