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
        public void onEnded() { events.add("ended"); }
        String next() throws InterruptedException {
            String e = events.poll(8, TimeUnit.SECONDS);
            assertNotNull("nothing happened", e);
            return e;
        }
    }

    private Listener listener(Config config, Log log) {
        return new Listener(config, config::sonioxKey, server.url("/ws").toString().replace("http", "ws"), log);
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

    /** Letting the button go must not lose the last words, even if the connection is not ready yet. */
    @Test public void finishingReportsTheLastWords() throws Exception {
        String words = new JSONObject().put("tokens", new JSONArray().put(token("Labas", "lt", true))).toString();
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        for (int i = 0; i < 2; i++) server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onMessage(WebSocket s, String text) {
                received.add(text.isEmpty() ? "end" : "setup");
                if (!text.isEmpty()) return;
                s.send(words);
                s.send("{\"tokens\":[],\"finished\":true}");
            }
            @Override public void onMessage(WebSocket s, ByteString bytes) { received.add("sound"); }
        }));
        for (boolean early : new boolean[]{true, false}) {
            Log log = new Log();
            Listener listener = listener(config("soniox"), log);
            listener.start();
            if (!early) assertEquals("connected true", log.next());
            listener.push(new byte[]{1, 0});
            listener.finish();
            listener.push(new byte[]{2, 0});  // too late
            if (early) assertEquals("connected true", log.next());
            assertEquals("live 1", log.next());
            assertEquals("heard Labas=", log.next());
            assertEquals("live 0", log.next());
            assertEquals("ended", log.next());
            for (String expected : List.of("setup", "sound", "end")) assertEquals(expected, received.poll(5, TimeUnit.SECONDS));
            assertNull(log.events.poll(700, TimeUnit.MILLISECONDS));  // and does not reconnect
        }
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
                l -> shown.add(l.id() + " " + l.status()), problems::add, now::get, null);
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

    // Several phones

    /** One phone in a test: its room, conversation, and what it reported. */
    private final class Phone implements Room.Events {
        final BlockingQueue<String> log = new LinkedBlockingQueue<>();
        final Config config;
        Room room;
        Conversation conversation;

        Phone(String me, String others) {
            config = new Config(me, others, "soniox", "", "", true, "k", "", "");
            conversation = new Conversation(config, 1, null, (text, language, toMe, started, cancelled) ->
                    log.add("ears " + language + " " + text + " " + toMe), l -> { }, log::add, now::get, h -> room.say(h));
        }

        public void onWelcome(String a, String b) { log.add("welcome " + a + " " + b); }
        public void onPeople(List<String> names) { log.add("people " + names); }
        public void onSaid(String from, Heard heard) {
            log.add("said " + from);
            conversation.handleFrom(from, heard);
        }
        public void onLive(String from, Heard heard) { log.add("live " + from + " " + heard.text()); }
        public void onKeysWanted(Room.Peer guest) { guest.lendKeys("L", "S", 60); }
        public void onKeys(String l, String s, int seconds) { log.add("keys " + l + s + seconds); }
        public void onKeysRefused(String why) { log.add(why); }
        public void onLost() { log.add("lost"); }

        void expect(String event) throws InterruptedException {
            List<String> seen = new ArrayList<>();
            for (String e; (e = log.poll(5, TimeUnit.SECONDS)) != null; seen.add(e)) if (e.equals(event)) return;
            fail("no '" + event + "' in " + seen);
        }
    }

    private static Room.Link link(java.net.Socket socket) {
        return new Room.Link() {
            public java.io.InputStream input() throws IOException { return socket.getInputStream(); }
            public java.io.OutputStream output() throws IOException { return socket.getOutputStream(); }
            public void close() throws IOException { socket.close(); }
        };
    }

    @Test public void aRoomIsJoinedWithItsCode() throws Exception {
        byte[] secret = Wifi.Invite.newSecret();
        BlockingQueue<Room.Link> phones = new LinkedBlockingQueue<>();
        try (java.net.ServerSocket door = Wifi.open()) {
            Wifi.host(door, secret, phones::add, () -> { });
            String text = new Wifi.Invite(List.of("127.0.0.2", "127.0.0.1"), door.getLocalPort(), secret).link();

            // Through a picture, as the camera sees it: turned, with a border, a few dots per pixel.
            List<String> rows = Qr.rows(text);
            int dot = 5, size = (rows.size() + 8) * dot;
            byte[] picture = new byte[size * size * 3 / 2];
            java.util.Arrays.fill(picture, (byte) 220);
            for (int y = 0; y < rows.size() * dot; y++) for (int x = 0; x < rows.size() * dot; x++) {
                if (rows.get(y / dot).charAt(x / dot) == '1') picture[(x + 4 * dot) * size + size - 1 - y - 4 * dot] = 30;
            }
            assertEquals(text, Qr.read(picture, size, size));
            assertNull(Qr.read(new byte[size * size * 3 / 2], size, size));
            Wifi.Invite invite = Wifi.Invite.parse(text);

            List<javax.net.SocketFactory> ways = List.of(javax.net.SocketFactory.getDefault());
            Phone host = new Phone("sk", "lt"), guest = new Phone("lt", "sk");
            host.room = Room.host("Host", "sk", "lt", host);
            guest.room = Room.join("Guest", Wifi.join(invite, ways), guest);
            host.room.add(phones.poll(5, TimeUnit.SECONDS));
            guest.expect("welcome sk lt");
            host.expect("people [Guest]");
            guest.room.askForKeys();
            guest.expect("keys LS60");
            String story = "ž".repeat(3900);  // longer than one encrypted piece with its translation
            guest.conversation.handle(new Heard("lt", story, story));
            host.expect("ears sk " + story + " true");
            host.room.live(new Heard("sk", "Ahoj", ""));
            guest.expect("live Host Ahoj");

            // Someone without the secret, or who only talks nonsense, never gets into the room.
            Wifi.Invite wrong = new Wifi.Invite(List.of("127.0.0.1"), door.getLocalPort(), Wifi.Invite.newSecret());
            assertThrows(IOException.class, () -> Wifi.join(wrong, ways));
            try (java.net.Socket nonsense = new java.net.Socket("127.0.0.1", door.getLocalPort())) {
                nonsense.getOutputStream().write("GET / HTTP/1.1 and a lot more text after it\n".getBytes());
                nonsense.setSoTimeout(5000);
                while (nonsense.getInputStream().read() >= 0) { }
            } catch (java.net.SocketException e) {
                // closed with unread bytes
            }
            assertNull(phones.poll(200, TimeUnit.MILLISECONDS));
            host.room.close();
            guest.expect("lost");
            guest.room.close();
        }
    }

    @Test public void otherCodesAreIgnored() {
        String good = new Wifi.Invite(List.of("192.168.1.20"), 5000, new byte[16]).link();
        assertEquals(List.of("192.168.1.20"), Wifi.Invite.parse(good).addresses());
        for (String bad : new String[] {null, "", "https://example.com", good + ",8.8.8.8", good + ",example.com", good + ",",
                good.replace("5000", "70000"), good.replace("5000", "x"), good.replace("AAAA/", "/"), good + "/"}) {
            assertNull(bad, Wifi.Invite.parse(bad));
        }
    }

    @Test public void phonesShareSentencesAndKeys() throws Exception {
        try (java.net.ServerSocket door = new java.net.ServerSocket(0)) {
            Phone host = new Phone("sk", "lt"), one = new Phone("lt", "sk"), two = new Phone("sk", "lt");
            host.room = Room.host("Host", "sk", "lt", host);
            one.room = Room.join("One", link(new java.net.Socket("127.0.0.1", door.getLocalPort())), one);
            host.room.add(link(door.accept()));
            one.expect("welcome sk lt");
            host.expect("people [One]");
            two.room = Room.join("Two", link(new java.net.Socket("127.0.0.1", door.getLocalPort())), two);
            host.room.add(link(door.accept()));
            host.expect("people [One, Two]");
            one.expect("people [Host, Two]");

            // The guest's sentence reaches everyone else, through the host.
            one.conversation.handle(HELLO);
            host.expect("ears sk Dobr\u00fd de\u0148 true");
            two.expect("ears sk Dobr\u00fd de\u0148 true");
            host.conversation.handle(new Heard("sk", "Ahoj", "Labas"));
            one.expect("ears lt Labas true");
            two.expect("said Host");
            // Same language: shown, not repeated. The other person's voice in my mic: ignored.
            host.conversation.handle(HELLO);
            one.room.live(new Heard("lt", "Kaip", ""));
            two.expect("live One Kaip");
            assertNull(two.log.poll(200, TimeUnit.MILLISECONDS));

            one.room.askForKeys();
            one.expect("keys LS60");

            // Names can change, and two people never share one.
            one.room.rename("Ona");
            host.expect("people [Ona, Two]");
            two.expect("people [Host, Ona]");
            two.room.rename("Ona");
            host.expect("people [Ona, Ona 2]");
            one.expect("people [Host, Ona 2]");
            host.room.rename("Jano");
            one.expect("people [Jano, Ona 2]");
            two.conversation.handle(new Heard("sk", "Ahoj", "Labas"));
            one.expect("said Ona 2");

            two.room.close();
            host.expect("people [Ona]");
            host.room.close();
            one.expect("lost");
        }
    }

    @Test public void nonsenseFromAnotherPhoneEndsOnlyThatConnection() throws Exception {
        try (java.net.ServerSocket door = new java.net.ServerSocket(0)) {
            Phone host = new Phone("sk", "lt");
            host.room = Room.host("Host", "sk", "lt", host);
            java.net.Socket bad = new java.net.Socket("127.0.0.1", door.getLocalPort());
            host.room.add(link(door.accept()));
            bad.getOutputStream().write("{\"type\":\"say\",\"text\":\"no hello\"}\n".getBytes());
            host.expect("people []");
            java.net.Socket big = new java.net.Socket("127.0.0.1", door.getLocalPort());
            host.room.add(link(door.accept()));
            try {
                big.getOutputStream().write(new byte[100_000]);
            } catch (IOException expected) {
                // hung up on us
            }
            host.expect("people []");
            host.room.close();
        }
    }

    @Test public void temporaryKeysAreRequested() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"api_key\":\"temp\",\"expires_at\":\"x\"}"));
        assertEquals("temp", Voice.temporaryKey(server.url("/v1").toString(), "key", "tts_rt", 3600));
        RecordedRequest request = server.takeRequest();
        assertEquals("/v1/auth/temporary-api-key", request.getPath());
        assertEquals("tts_rt", new JSONObject(request.getBody().readUtf8()).getString("usage_type"));
    }

    @Test public void setupProblemsAreNamed() {
        assertNull(config("soniox").problem());
        assertNotNull(new Config("sk", "sk", "soniox", "", "", true, "k", "", "").problem());
        assertTrue(new Config("sk", "lt", "soniox+openai", "", "", true, "k", "", "").problem().contains("OpenAI"));
    }
}
