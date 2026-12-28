package dev.wearabletranslator;

import java.io.IOException;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Soniox text to speech, and the lists of languages and voices it offers. */
final class Voice {
    static final String TTS_URL = "https://tts-rt.soniox.com/tts";
    static final String API_URL = "https://api.soniox.com/v1";
    static final String MODEL = "tts-rt-v2";
    static final int RATE = 24000;

    private Voice() {}

    /** Raw 16-bit mono sound that can be played while it still arrives. The caller closes it. */
    static Response speak(String url, String key, String text, String language, String voice)
            throws IOException {
        try {
            JSONObject body = new JSONObject().put("model", MODEL).put("language", language)
                    .put("voice", voice).put("audio_format", "pcm_s16le").put("sample_rate", RATE)
                    .put("text", text);
            return Http.send(Http.CLIENT, new Request.Builder().url(url)
                    .header("Authorization", "Bearer " + key).post(Http.body(body)).build(), "Soniox");
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /**
     * {"languages": ["lt", ...], "voices": ["Adrian", ...]}, with only languages that can be both
     * heard and spoken. Also proves that the key works.
     */
    static JSONObject catalog(String api, String key) throws IOException {
        JSONObject heard = model(get(api + "/models", key), Listener.MODEL);
        JSONObject spoken = model(get(api + "/tts-models", key), MODEL);
        JSONArray languages = new JSONArray();
        JSONArray voices = new JSONArray();
        java.util.Set<String> hears = codes(heard, "languages", "code");
        for (String code : codes(spoken, "languages", "code")) if (hears.contains(code)) languages.put(code);
        for (String id : codes(spoken, "voices", "id")) voices.put(id);
        try {
            return new JSONObject().put("languages", languages).put("voices", voices);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** A key for another phone that stops working after `seconds`. The use is billed to `key`. */
    static String temporaryKey(String api, String key, String use, int seconds) throws IOException {
        try {
            JSONObject body = new JSONObject().put("usage_type", use).put("expires_in_seconds", seconds);
            String lent = Http.json(Http.CLIENT, new Request.Builder().url(api + "/auth/temporary-api-key")
                    .header("Authorization", "Bearer " + key).post(Http.body(body)).build(), "Soniox")
                    .optString("api_key");
            if (lent.isEmpty()) throw new IOException("Soniox returned no temporary key");
            return lent;
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private static JSONObject get(String url, String key) throws IOException {
        return Http.json(Http.CLIENT, new Request.Builder().url(url)
                .header("Authorization", "Bearer " + key).build(), "Soniox");
    }

    private static JSONObject model(JSONObject reply, String id) {
        JSONArray models = reply.optJSONArray("models");
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model != null && model.optString("id").equals(id)) return model;
        }
        return new JSONObject();
    }

    private static java.util.Set<String> codes(JSONObject model, String list, String field) {
        java.util.Set<String> result = new java.util.LinkedHashSet<>();
        JSONArray items = model.optJSONArray(list);
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && !item.optString(field).isEmpty()) result.add(item.optString(field));
        }
        return result;
    }
}
