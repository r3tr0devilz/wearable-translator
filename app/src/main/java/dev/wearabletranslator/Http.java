package dev.wearabletranslator;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.json.JSONException;
import org.json.JSONObject;

final class Http {
    static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS)  // notices a lost connection
            .build();
    /** For text translation: a later answer would be too late to be useful. */
    static final OkHttpClient QUICK = CLIENT.newBuilder().callTimeout(8, TimeUnit.SECONDS).build();

    private Http() {}

    static RequestBody body(JSONObject json) {
        return RequestBody.create(json.toString(), JSON);
    }

    /** The caller closes the response. Throws if the service said no. */
    static Response send(OkHttpClient client, Request request, String service) throws IOException {
        Response response = client.newCall(request).execute();
        if (response.isSuccessful()) return response;
        try (response) {
            throw new IOException(refusal(service, response.code()));
        }
    }

    static JSONObject json(OkHttpClient client, Request request, String service) throws IOException {
        try (Response response = send(client, request, service)) {
            return new JSONObject(response.body().string());
        } catch (JSONException e) {
            throw new IOException(service + " sent an answer the app does not understand", e);
        }
    }

    /** A plain explanation of an HTTP status or Soniox error code. */
    static String refusal(String service, int code) {
        return switch (code) {
            case 401, 403 -> service + " did not accept the key. Check it in Settings";
            case 402 -> service + " says the account is out of credit";
            case 429 -> service + " says you reached a usage limit";
            default -> service + " returned error " + code;
        };
    }

    /** Trying again with the same key and settings cannot help. */
    static boolean permanent(int code) {
        return code >= 400 && code < 500 && code != 408 && code != 429;
    }
}
