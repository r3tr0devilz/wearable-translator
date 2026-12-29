package dev.wearabletranslator;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Phones in one conversation. One phone hosts and passes sentences on between the others. Each
 * phone sends what its own person said, already translated, as one line of JSON. Works over any
 * connection: Wi-Fi, Bluetooth, or a plain socket in tests.
 */
final class Room implements Closeable {
    static final int MAX_GUESTS = 8;
    private static final int MAX_MESSAGE_BYTES = 32_768;

    /** An open connection to one other phone. */
    interface Link extends Closeable {
        InputStream input() throws IOException;
        OutputStream output() throws IOException;
    }

    /** Called from connection threads. */
    interface Events {
        /** A guest learned the host's languages: what the host speaks and what it hears from others. */
        void onWelcome(String hostLanguage, String otherLanguage);
        /** The names of the other phones changed. */
        void onPeople(List<String> names);
        void onSaid(String from, Heard heard);
        /** Words being spoken on another phone. Empty text once the sentence is finished. */
        void onLive(String from, Heard heard);
        /** A guest without a key asks the host. Answer with lendKeys or refuseKeys. */
        void onKeysWanted(Peer guest);
        void onKeys(String listen, String speak, int seconds);
        void onKeysRefused(String why);
        /** The guest lost the host. */
        void onLost();
    }

    private final boolean host;
    private volatile String name;
    private final String myLanguage;
    private final String otherLanguage;
    private final Events events;
    private final List<Peer> peers = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    private Room(boolean host, String name, String myLanguage, String otherLanguage, Events events) {
        this.host = host;
        this.name = name;
        this.myLanguage = myLanguage;
        this.otherLanguage = otherLanguage;
        this.events = events;
    }

    static Room host(String name, String myLanguage, String otherLanguage, Events events) {
        return new Room(true, name, myLanguage, otherLanguage, events);
    }

    static Room join(String name, Link host, Events events) throws IOException {
        Room room = new Room(false, name, "", "", events);
        room.start(host);
        return room;
    }

    /** Host only: another phone connected. */
    void add(Link guest) throws IOException {
        if (closed || peers.size() >= MAX_GUESTS) {
            guest.close();
            return;
        }
        start(guest);
    }

    private void start(Link link) throws IOException {
        Peer peer = new Peer(link);
        peers.add(peer);
        peer.send(hello());
        peer.reader.start();
    }

    private JSONObject hello() {
        JSONObject hello = put(message("hello"), "name", name);
        return host ? put(hello, "languages", new JSONArray().put(myLanguage).put(otherLanguage)) : hello;
    }

    /** Takes effect on the other phones too. A guest tells the host, which tells everyone. */
    void rename(String wanted) {
        if (wanted.equals(name)) return;
        if (host) {
            synchronized (this) {
                name = unused(wanted, null);
            }
            tellPeople();
        } else {
            name = wanted;
            for (Peer peer : peers) peer.send(hello());
        }
    }

    /** Two people called the same become "Ona" and "Ona 2". Only the host decides this. */
    private String unused(String wanted, Peer owner) {
        String base = cut(wanted.isBlank() ? "Phone" : wanted.trim(), 40), free = base;
        for (int n = 2; taken(free, owner); n++) free = base + " " + n;
        return free;
    }

    private boolean taken(String wanted, Peer owner) {
        if (owner != null && wanted.equals(name)) return true;
        for (Peer peer : peers) if (peer != owner && wanted.equals(peer.name)) return true;
        return false;
    }

    void say(Heard heard) {
        share("say", heard);
    }

    void live(Heard heard) {
        share("live", heard);
    }

    private void share(String type, Heard heard) {
        JSONObject message = message(type);
        put(message, "from", name);
        put(message, "language", heard.language());
        put(message, "text", heard.text());
        put(message, "translation", heard.translation());
        for (Peer peer : peers) if (peer.name != null) peer.send(message);
    }

    /** Guest only. */
    void askForKeys() {
        for (Peer peer : peers) peer.send(message("keys?"));
    }

    @Override public void close() {
        closed = true;
        for (Peer peer : peers) peer.close();
        peers.clear();
    }

    private void tellPeople() {
        List<String> all = new ArrayList<>();
        for (Peer peer : peers) if (peer.name != null) all.add(peer.name);
        events.onPeople(all);
        for (Peer peer : peers) {
            JSONArray others = new JSONArray().put(name);
            for (Peer other : peers) if (other != peer && other.name != null) others.put(other.name);
            JSONObject message = message("people");
            put(message, "names", others);
            peer.send(message);
        }
    }

    private static JSONObject message(String type) {
        return put(new JSONObject(), "type", type);
    }

    private static JSONObject put(JSONObject json, String name, Object value) {
        try {
            return json.put(name, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String cut(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length);
    }

    final class Peer {
        private final Link link;
        private final OutputStream output;
        private final ExecutorService writer = Executors.newSingleThreadExecutor();
        private final Thread reader = new Thread(this::read, "phone");
        private volatile String name;

        private Peer(Link link) throws IOException {
            this.link = link;
            this.output = link.output();
        }

        void lendKeys(String listen, String speak, int seconds) {
            JSONObject message = message("keys");
            put(message, "listen", listen);
            put(message, "speak", speak);
            send(put(message, "seconds", seconds));
        }

        void refuseKeys(String why) {
            send(put(message("no keys"), "why", why));
        }

        private void send(JSONObject message) {
            byte[] line = (message + "\n").getBytes(StandardCharsets.UTF_8);
            try {
                writer.execute(() -> {
                    try {
                        output.write(line);
                        output.flush();
                    } catch (IOException e) {
                        close();
                    }
                });
            } catch (RejectedExecutionException e) {
                // already closed
            }
        }

        private void close() {
            writer.shutdownNow();
            try {
                link.close();
            } catch (IOException e) {
                // gone already
            }
        }

        private void read() {
            try (InputStream input = new BufferedInputStream(link.input())) {
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                for (int b; (b = input.read()) >= 0; ) {
                    if (b != '\n') {
                        if (line.size() >= MAX_MESSAGE_BYTES) throw new IOException("message too long");
                        line.write(b);
                        continue;
                    }
                    JSONObject message = new JSONObject(new String(line.toByteArray(), StandardCharsets.UTF_8));
                    line.reset();
                    if (!closed) receive(message);
                }
            } catch (Exception e) {
                // handled below: a phone that sends nonsense is disconnected
            }
            close();
            if (!peers.remove(this) || closed) return;
            if (host) tellPeople();
            else events.onLost();
        }

        private void receive(JSONObject message) {
            String type = message.optString("type");
            if (type.equals("hello")) {
                if (host) {
                    synchronized (Room.this) {
                        name = unused(message.optString("name"), this);
                    }
                    tellPeople();
                } else {
                    name = cut(message.optString("name"), 40);
                    JSONArray languages = message.optJSONArray("languages");
                    if (languages == null || languages.length() != 2) throw new IllegalArgumentException("languages");
                    events.onWelcome(languages.optString(0), languages.optString(1));
                }
                return;
            }
            if (name == null) throw new IllegalArgumentException("no hello");
            switch (type) {
                case "say", "live" -> {
                    // The host knows who sent it. A guest has to trust the host.
                    String from = host ? name : cut(message.optString("from"), 50);
                    Heard heard = new Heard(message.optString("language"), cut(message.optString("text"), 4000),
                            cut(message.optString("translation"), 4000));
                    if (host) {
                        put(message, "from", from);
                        for (Peer other : peers) if (other != this && other.name != null) other.send(message);
                    }
                    if (type.equals("say")) events.onSaid(from, heard);
                    else events.onLive(from, heard);
                }
                case "people" -> {
                    if (host) return;
                    List<String> names = new ArrayList<>();
                    JSONArray all = message.optJSONArray("names");
                    for (int i = 0; all != null && i < Math.min(all.length(), MAX_GUESTS); i++) {
                        names.add(cut(all.optString(i), 50));
                    }
                    events.onPeople(names);
                }
                case "keys?" -> {
                    if (host) events.onKeysWanted(this);
                }
                case "keys" -> {
                    if (!host) events.onKeys(message.optString("listen"), message.optString("speak"), message.optInt("seconds"));
                }
                case "no keys" -> {
                    if (!host) events.onKeysRefused(cut(message.optString("why"), 200));
                }
                default -> { }  // from a newer version of the app
            }
        }
    }
}
