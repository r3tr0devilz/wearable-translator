package dev.wearabletranslator;

import android.os.Handler;
import android.os.Looper;
import java.util.List;
import java.util.function.Consumer;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the screen shows. It outlives the screen, so the conversation is still there when you open
 * the app again. Kept in memory only, never saved. Use it from the main thread.
 */
final class Hub {
    enum State { OFF, CONNECTING, LISTENING, MUTED }

    /** The connection to other phones. HOSTING may still be waiting for the first one. */
    enum Phones { OFF, HOSTING, JOINING, JOINED }

    static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int KEEP_LINES = 200;
    private static final Map<Integer, Line> LINES = new LinkedHashMap<>();
    private static JSONArray live = new JSONArray();
    static Phones phones = Phones.OFF;
    private static List<String> people = List.of();
    private static String phonesProblem = "";
    /** Connected over Wi-Fi with a QR code, not over Bluetooth. */
    static boolean wifi;
    /** What the QR code says while this phone runs a room. Empty without a network. */
    static String invite = "";
    private static int nextId = 1;
    static State state = State.OFF;
    static String notice = "";
    private static Consumer<JSONObject> screen;

    private Hub() {}

    static void attach(Consumer<JSONObject> to) {
        screen = to;
    }

    static void send(JSONObject event) {
        if (screen != null) screen.accept(event);
    }

    static JSONObject event(String type) {
        return put(new JSONObject(), "type", type);
    }

    static JSONObject put(JSONObject json, String name, Object value) {
        try {
            return json.put(name, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static void show(Line line) {
        if (line.id() < nextId && !LINES.containsKey(line.id())) return;  // cleared or dropped
        nextId = Math.max(nextId, line.id() + 1);
        if (!LINES.containsKey(line.id()) && LINES.size() >= KEEP_LINES) {
            LINES.remove(LINES.keySet().iterator().next());
        }
        LINES.put(line.id(), line);
        send(put(event("line"), "line", line.json()));
    }

    static int nextId() {
        return nextId;
    }

    /** `now` holds {mine, from, language, text, translation} for everyone speaking. */
    static void live(JSONArray now) {
        live = now;
        send(put(event("live"), "live", live));
    }

    static void phones(Phones now, List<String> names, String problem) {
        phones = now;
        people = List.copyOf(names);
        phonesProblem = problem;
        send(phonesEvent());
    }

    static JSONObject phonesEvent() {
        JSONObject event = put(put(put(event("phones"), "state", phones.name().toLowerCase(java.util.Locale.ROOT)),
                "people", new JSONArray(people)), "problem", phonesProblem);
        return put(put(event, "wifi", wifi), "code", new JSONArray(invite.isEmpty() ? List.of() : Qr.rows(invite)));
    }

    static void state(State now, String message) {
        state = now;
        notice = message;
        send(stateEvent());
    }

    static JSONObject stateEvent() {
        return put(put(event("state"), "state", state.name().toLowerCase(java.util.Locale.ROOT)), "notice", notice);
    }

    static void clear() {
        LINES.clear();
        send(event("clear"));
    }

    static JSONArray linesJson() {
        JSONArray all = new JSONArray();
        LINES.values().forEach(line -> all.put(line.json()));
        return all;
    }

    static JSONArray liveJson() {
        return live;
    }
}
