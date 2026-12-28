package dev.wearabletranslator;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Streams the microphone to Soniox and reports what people say. Reconnects by itself. */
final class Listener {
    interface Events {
        void onHeard(Heard heard);
        /** Words of the sentence being spoken. Empty once it is finished. */
        void onLive(List<Heard> live);
        void onConnected(boolean connected);
        /** Listening cannot go on, for example because of a wrong key. */
        void onFailed(String message);
    }

    static final String URL = "wss://stt-rt.soniox.com/transcribe-websocket";
    static final String MODEL = "stt-rt-v6";
    static final int RATE = 16000;
    /** Audio kept while the network is away. Older audio would be translated too late. */
    private static final int KEEP_BYTES = RATE * 2 * 6;

    private final Config config;
    private final java.util.function.Supplier<String> key;
    private final String url;
    private final Events events;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ArrayDeque<ByteString> waiting = new ArrayDeque<>();
    private int waitingBytes;
    private WebSocket socket;
    private boolean open;
    private boolean stopped;
    private int failures;

    Listener(Config config, java.util.function.Supplier<String> key, String url, Events events) {
        this.config = config;
        this.key = key;
        this.url = url;
        this.events = events;
    }

    synchronized void start() {
        if (stopped) return;
        Request request = new Request.Builder().url(url)
                .header("Authorization", "Bearer " + key.get()).build();
        socket = Http.CLIENT.newWebSocket(request, new Connection());
    }

    synchronized void push(byte[] pcm) {
        if (stopped) return;
        ByteString audio = ByteString.of(pcm);
        if (open && socket.queueSize() < KEEP_BYTES) {
            socket.send(audio);
            return;
        }
        if (open) return;  // the network is too slow, skip instead of falling behind
        waiting.add(audio);
        waitingBytes += audio.size();
        while (waitingBytes > KEEP_BYTES) waitingBytes -= waiting.remove().size();
    }

    synchronized void stop() {
        stopped = true;
        open = false;
        waiting.clear();
        timer.shutdownNow();
        if (socket != null) socket.cancel();
    }

    private synchronized boolean current(WebSocket s) {
        return !stopped && s == socket;
    }

    private JSONObject setup() throws JSONException {
        JSONObject setup = new JSONObject().put("model", MODEL).put("audio_format", "pcm_s16le")
                .put("sample_rate", RATE).put("num_channels", 1)
                .put("language_hints", new JSONArray().put(config.me()).put(config.others()))
                .put("enable_language_identification", true)
                .put("enable_endpoint_detection", true);
        if (!config.separateTranslation()) {
            setup.put("translation", new JSONObject().put("type", "two_way")
                    .put("language_a", config.me()).put("language_b", config.others()));
        }
        return setup;
    }

    private void lost(WebSocket s, Integer code) {
        synchronized (this) {
            if (!current(s)) return;
            open = false;
            socket = null;
            if (code != null && Http.permanent(code)) {
                stopped = true;
                timer.shutdownNow();
            } else {
                long wait = Math.min(8000, 500L << Math.min(failures++, 4));
                timer.schedule(this::start, wait, TimeUnit.MILLISECONDS);
            }
        }
        s.cancel();
        events.onLive(List.of());
        if (code != null && Http.permanent(code)) events.onFailed(Http.refusal("Soniox", code));
        else events.onConnected(false);
    }

    private final class Connection extends WebSocketListener {
        private final Sentences sentences = new Sentences();

        @Override public void onOpen(WebSocket s, Response response) {
            synchronized (Listener.this) {
                if (!current(s)) return;
                try {
                    s.send(setup().toString());
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
                while (!waiting.isEmpty()) s.send(waiting.remove());
                waitingBytes = 0;
                open = true;
            }
            events.onConnected(true);
        }

        @Override public void onMessage(WebSocket s, String text) {
            if (!current(s)) return;
            JSONObject message;
            try {
                message = new JSONObject(text);
            } catch (JSONException e) {
                return;
            }
            int code = message.optInt("error_code");
            if (code != 0) {
                finish();
                lost(s, code);
                return;
            }
            synchronized (Listener.this) {
                failures = 0;
            }
            JSONArray tokens = message.optJSONArray("tokens");
            if (tokens != null) {
                List<Heard> before = sentences.live();
                List<Heard> done = sentences.add(tokens);
                if (!done.isEmpty() || !before.equals(sentences.live())) events.onLive(sentences.live());
                done.forEach(events::onHeard);
            }
            if (message.optBoolean("finished")) {
                finish();
                lost(s, null);
            }
        }

        /** Keep what was already heard when a connection ends in the middle of a sentence. */
        private void finish() {
            sentences.flush().forEach(events::onHeard);
        }

        @Override public void onClosing(WebSocket s, int code, String reason) {
            if (!current(s)) return;
            finish();
            lost(s, null);
        }

        @Override public void onFailure(WebSocket s, Throwable error, Response response) {
            if (!current(s)) return;
            finish();
            lost(s, response == null ? null : response.code());
        }
    }
}
