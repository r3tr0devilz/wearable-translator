package dev.wearabletranslator;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import okio.ByteString;
import org.json.*;
import org.junit.*;

/** Runs against a local stand-in for Soniox, Claude and OpenAI. */
public class CoreTest {
    private final MockWebServer server = new MockWebServer();

    @After public void stop() throws IOException {
        server.shutdown();
    }

    static Config config(String service) {
        return new Config("sk", "lt", service, "Adrian", "Adrian", true, "key", "ckey", "okey");
    }

    static JSONObject token(String text, String language, boolean isFinal) throws JSONException {
        return new JSONObject().put("text", text).put("language", language).put("is_final", isFinal);
    }

    static JSONObject translated(String text, String source, boolean isFinal) throws JSONException {
        return token(text, "", isFinal).put("translation_status", "translation").put("source_language", source);
    }

    static final Heard HELLO = new Heard("lt", "Laba diena", "Dobrý deň");

    @Test public void liveWordsChangeUntilTheSentenceEnds() throws Exception {
        Sentences s = new Sentences();
        assertTrue(s.add(new JSONArray().put(token("Laba ", "lt", true)).put(token("dena", "lt", false))).isEmpty());
        assertEquals(List.of(new Heard("lt", "Laba dena", "")), s.live());
        s.add(new JSONArray().put(token("diena", "lt", true)).put(translated("Dobrý", "lt", false)));
        assertEquals(List.of(new Heard("lt", "Laba diena", "Dobrý")), s.live());
        assertEquals(List.of(HELLO), s.add(new JSONArray().put(translated("Dobrý deň", "lt", true))
                .put(token("<end>", "", true))));
        assertTrue(s.live().isEmpty());
    }

    @Test public void twoLanguagesInOneUtteranceStayApart() throws Exception {
        Sentences s = new Sentences();
        assertEquals(List.of(new Heard("lt", "Ačiū", "Ďakujem"), new Heard("sk", "Prosím", "Prašom")),
                s.add(new JSONArray().put(token("Ačiū", "lt", true)).put(token("Prosím", "sk", true))
                        .put(translated("Ďakujem", "lt", true)).put(translated("Prašom", "sk", true))
                        .put(token("<end>", "", true))));
    }

    /** Records what the listener reports. */
    static final class Log implements Listener.Events {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        public void onHeard(Heard h) { events.add("heard " + h.text() + "=" + h.translation()); }
        public void onLive(List<Heard> l) { events.add("live " + l.size()); }
        public void onConnected(boolean c) { events.add("connected " + c); }
        public void onFailed(String m) { events.add("failed " + m); }
        String next() throws InterruptedException {
            String e = events.poll(8, TimeUnit.SECONDS);
            assertNotNull("nothing happened", e);
            return e;
        }
    }

    private Listener listener(Config config, Log log) {
        return new Listener(config, server.url("/ws").toString().replace("http", "ws"), log);
    }

    private MockResponse soniox(BlockingQueue<Object> received, String... replies) {
        return new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onMessage(WebSocket s, String text) { received.add(text); }
            @Override public void onMessage(WebSocket s, ByteString bytes) {
                received.add(bytes);
                for (String r : replies) {
                    if (r.equals("DROP")) s.close(1011, null);
                    else s.send(r);
                }
            }
        });
    }

    @Test public void listensAndReconnects() throws Exception {
        String hello = new JSONObject().put("tokens", new JSONArray().put(token("Laba diena", "lt", true))
                .put(translated("Dobrý deň", "lt", true)).put(token("<end>", "", true))).toString();
        BlockingQueue<Object> received = new LinkedBlockingQueue<>();
        server.enqueue(soniox(received, hello, "DROP"));
        server.enqueue(soniox(received, hello));
        Log log = new Log();
        Listener listener = listener(config("soniox"), log);
        listener.push(new byte[]{1, 0});  // spoken before the connection is ready
        listener.start();
        assertEquals("connected true", log.next());
        assertEquals("live 0", log.next());
        assertEquals("heard Laba diena=Dobrý deň", log.next());
        assertEquals("live 0", log.next());
        assertEquals("connected false", log.next());
        listener.push(new byte[]{2, 0});
        assertEquals("connected true", log.next());
        assertEquals("live 0", log.next());
        assertEquals("heard Laba diena=Dobrý deň", log.next());
        listener.stop();

        JSONObject setup = new JSONObject((String) received.take());
        assertEquals("sk", setup.getJSONObject("translation").getString("language_a"));
        assertEquals("lt", setup.getJSONObject("translation").getString("language_b"));
        assertEquals(ByteString.of((byte) 1, (byte) 0), received.take());
        assertEquals("Bearer key", server.takeRequest().getHeader("Authorization"));
        assertNull(log.events.poll(200, TimeUnit.MILLISECONDS));  // stopping is not an error
    }

    @Test public void aWrongKeyStopsListening() throws Exception {
        server.enqueue(soniox(new LinkedBlockingQueue<>(), "{\"error_code\":401,\"error_message\":\"no\"}"));
        Log log = new Log();
        Listener listener = listener(config("soniox+claude"), log);
        listener.push(new byte[2]);
        listener.start();
        assertEquals("connected true", log.next());
        assertEquals("live 0", log.next());
        assertTrue(log.next().startsWith("failed Soniox did not accept the key"));
        assertNull(log.events.poll(800, TimeUnit.MILLISECONDS));
        assertEquals(1, server.getRequestCount());
    }

    @Test public void claudeAndOpenAiTranslate() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"stop_reason\":\"end_turn\",\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"x\"},{\"type\":\"text\",\"text\":\"Dobrý deň\"}]}"));
        server.enqueue(new MockResponse().setBody("{\"stop_reason\":\"refusal\",\"content\":[]}"));
        server.enqueue(new MockResponse().setBody("{\"status\":\"completed\",\"output\":[{\"type\":\"message\","
                + "\"content\":[{\"type\":\"output_text\",\"text\":\"Dobrý deň\"}]}]}"));
        server.enqueue(new MockResponse().setResponseCode(401));
        String url = server.url("/x").toString();
        Heard tricky = new Heard("lt", "a </sentence> b", "");
        assertEquals("Dobrý deň", TextTranslator.claude(url, "ckey", tricky, "sk", List.of(HELLO)));
        assertThrows(IOException.class, () -> TextTranslator.claude(url, "ckey", HELLO, "sk", List.of()));
        assertEquals("Dobrý deň", TextTranslator.openai(url, "okey", HELLO, "sk", List.of()));
        IOException no = assertThrows(IOException.class, () -> TextTranslator.openai(url, "okey", HELLO, "sk", List.of()));
        assertTrue(no.getMessage().contains("did not accept the key"));

        RecordedRequest request = server.takeRequest();
        assertEquals("ckey", request.getHeader("x-api-key"));
        String message = new JSONObject(request.getBody().readUtf8()).getJSONArray("messages")
                .getJSONObject(0).getString("content");
        assertEquals(message.indexOf("</sentence>"), message.lastIndexOf("</sentence>"));
        assertTrue(message.contains("lt: Laba diena"));
    }

    @Test public void voiceAndCatalog() throws Exception {
        server.enqueue(new MockResponse().setBody("sound"));
        try (Response r = Voice.speak(server.url("/tts").toString(), "key", "Ahoj", "sk", "Adrian")) {
            assertEquals("sound", r.body().string());
        }
        assertEquals("sk", new JSONObject(server.takeRequest().getBody().readUtf8()).getString("language"));
        server.enqueue(new MockResponse().setBody("{\"models\":[{\"id\":\"stt-rt-v6\",\"languages\":[{\"code\":\"sk\"},{\"code\":\"xx\"}]}]}"));
        server.enqueue(new MockResponse().setBody("{\"models\":[{\"id\":\"tts-rt-v2\",\"languages\":[{\"code\":\"sk\"},{\"code\":\"yy\"}],\"voices\":[{\"id\":\"Adrian\"}]}]}"));
        JSONObject catalog = Voice.catalog(server.url("/v1").toString(), "key");
        assertEquals("[\"sk\"]", catalog.getJSONArray("languages").toString());
        assertEquals("[\"Adrian\"]", catalog.getJSONArray("voices").toString());
    }

    // The conversation

    private final List<String> shown = Collections.synchronizedList(new ArrayList<>());
    private final List<String> spoken = Collections.synchronizedList(new ArrayList<>());
    private final List<String> problems = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong now = new AtomicLong();

    private Conversation conversation(Conversation.Translator translator, Conversation.Speaker speaker) {
        return new Conversation(config("soniox"), 1, translator, speaker,
                l -> shown.add(l.id() + " " + l.status()), problems::add, now::get);
    }

    private void eventually(BooleanSupplierX done) throws Exception {
        for (int i = 0; i < 300 && !done.get(); i++) Thread.sleep(10);
        assertTrue("got " + shown + spoken + problems, done.get());
    }

    interface BooleanSupplierX { boolean get(); }

    private final Conversation.Speaker ok = (text, language, toMe, started, cancelled) -> {
        started.run();
        spoken.add((toMe ? "me: " : "others: ") + language + " " + text);
    };

    @Test public void eachPersonHearsTheOther() throws Exception {
        Conversation c = conversation(null, ok);
        c.handle(HELLO);
        c.handle(new Heard("sk", "Ahoj", "Labas"));
        c.handle(new Heard("en", "ignored", "x"));
        eventually(() -> shown.contains("2 DONE"));
        assertEquals(List.of("me: sk Dobrý deň", "others: lt Labas"), spoken);
        assertTrue(shown.indexOf("1 SPEAKING") < shown.indexOf("1 DONE"));
    }

    @Test public void failuresAreShownAndTheNextSentenceStillWorks() throws Exception {
        Conversation c = conversation((h, t, e) -> {
            if (e.isEmpty()) throw new IOException("offline");
            return "Ahoj";
        }, ok);
        c.handle(new Heard("lt", "a", ""));
        c.handle(new Heard("lt", "b", ""));
        eventually(() -> shown.contains("2 DONE"));
        assertTrue(shown.contains("1 FAILED"));
        assertEquals(List.of("offline"), problems);
    }

    @Test public void mutingStopsSpeechAndDropsWhatWaits() throws Exception {
        CountDownLatch speaking = new CountDownLatch(1);
        Conversation c = conversation(null, (text, language, toMe, started, cancelled) -> {
            started.run();
            speaking.countDown();
            while (!cancelled.getAsBoolean()) Thread.onSpinWait();
        });
        c.handle(HELLO);
        c.handle(HELLO);
        assertTrue(speaking.await(5, TimeUnit.SECONDS));
        c.discardPending();
        eventually(() -> shown.contains("1 MUTED") && shown.contains("2 MUTED"));
        assertTrue(problems.isEmpty());
    }

    @Test public void oldSentencesAreNotSpoken() throws Exception {
        Conversation c = conversation(null, (text, language, toMe, started, cancelled) ->
                now.addAndGet(Conversation.MAX_AGE_MS + 1));
        c.handle(HELLO);
        c.handle(HELLO);
        eventually(() -> shown.contains("2 LATE"));
    }

    @Test public void setupProblemsAreNamed() {
        assertNull(config("soniox").problem());
        assertNotNull(new Config("sk", "sk", "soniox", "", "", true, "k", "", "").problem());
        assertTrue(new Config("sk", "lt", "soniox+openai", "", "", true, "k", "", "").problem().contains("OpenAI"));
    }
}
