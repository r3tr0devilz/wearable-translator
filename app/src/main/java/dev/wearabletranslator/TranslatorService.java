package dev.wearabletranslator;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import java.io.Closeable;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import javax.net.SocketFactory;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

/** Keeps translating with the screen locked. Its notification can mute and stop it. */
public final class TranslatorService extends Service {
    static final String LISTEN = "listen";
    static final String MUTE = "mute";
    /** The button was let go: closes the microphone, but still translates what was said. */
    static final String RELEASE = "release";
    /** Swiped up while holding: the microphone stays on. */
    static final String LOCK = "lock";
    /** Extra for LISTEN: only until the button is let go. */
    static final String HOLD = "hold";
    static final String STOP = "stop";
    static final String CHANGED = "changed";
    static final String HOST = "host";
    static final String JOIN = "join";
    /** Extra for HOST and JOIN: over Wi-Fi with a QR code instead of Bluetooth. */
    static final String WIFI = "wifi";
    private static final int LOOK_AGAIN_MS = 3000;
    private static final int LEND_SECONDS = 3600;
    private static final int REJOIN_TRIES = 10;
    private static final String CHANNEL = "listening";
    private static final int NOTIFICATION = 1;

    /**
     * One conversation with fixed settings. It goes on after the button is let go, to translate the
     * last words, and with several phones also while muted, to hear the others.
     */
    private final class Session {
        final Config config;
        final Conversation conversation;
        private final List<Ear> ears = new ArrayList<>();
        private Ear ear;  // the latest one
        private List<Heard> mine = List.of();
        private final Map<String, Heard> theirs = new LinkedHashMap<>();
        private long lastSent;

        Session(Config config) {
            this.config = config;
            Room shared = room;
            conversation = new Conversation(config, Hub.nextId(),
                    (heard, target, earlier) -> TextTranslator.translate(config, heard, target, earlier),
                    this::speak, line -> Hub.MAIN.post(() -> Hub.show(line)), this::notice,
                    SystemClock::elapsedRealtime, shared == null ? null : shared::say);
        }

        /** One stretch of listening. Its last words may still arrive after the microphone closed. */
        private final class Ear implements Listener.Events {
            private boolean finishing;
            private final Listener listener = new Listener(config, () -> listenKey(config), Listener.URL, this);
            private final Sound.Mic mic = sound.new Mic(listener::push,
                    level -> post(() -> { if (!finishing) onLevel(level); }), message -> post(() -> failed(message)));

            private void post(Runnable action) {
                ifCurrent(() -> {
                    if (ears.contains(this)) action.run();
                });
            }

            void start() {
                listener.start();
                mic.start();
            }

            /** People let go a little too early, so it listens a moment longer. */
            void finishSoon() {
                finishing = true;
                Hub.MAIN.postDelayed(this::finish, 250);
            }

            void finish() {
                mic.close();
                listener.finish();
            }

            void stop() {
                mic.close();
                listener.stop();
            }

            private void failed(String message) {
                if (finishing) Session.this.notice(message);
                else mute(message);
            }

            @Override public void onHeard(Heard heard) {
                post(() -> conversation.handle(heard));
            }

            @Override public void onLive(List<Heard> live) {
                post(() -> {
                    if (ear == this) Session.this.onLive(live);
                });
            }

            @Override public void onConnected(boolean connected) {
                post(() -> {
                    if (finishing) return;
                    Hub.state(connected ? Hub.State.LISTENING : Hub.State.CONNECTING, "");
                    showNotification();
                });
            }

            @Override public void onFailed(String message) {
                post(() -> failed(message));
            }

            @Override public void onEnded() {
                post(() -> ears.remove(this));
            }
        }

        void openMic() {
            if (ear != null && ear.finishing) ear.finish();
            else closeMic();
            ear = new Ear();
            ears.add(ear);
            ear.start();
        }

        /** Closes the microphone, but still translates what was said. */
        void finishMic() {
            if (ear != null && !ear.finishing) ear.finishSoon();
        }

        void closeMic() {
            ears.forEach(Ear::stop);
            ears.clear();
            ear = null;
            onLive(List.of());
        }

        void close() {
            closeMic();
            conversation.close();
        }

        private void speak(String text, String language, boolean toMe, Runnable started,
                           java.util.function.BooleanSupplier cancelled) throws java.io.IOException {
            boolean ears = toMe && sound.hasEarphones();
            if (toMe && !config.speakerForMe() && !ears) return;  // read it instead
            // The loudspeaker would drown out the person who is holding the button.
            while (held && !ears && !cancelled.getAsBoolean()) SystemClock.sleep(30);
            if (cancelled.getAsBoolean()) return;
            try (Response voice = Voice.speak(Voice.TTS_URL, speakKey(config), text, language,
                    toMe ? config.myVoice() : config.theirVoice())) {
                sound.play(voice.body().byteStream(), toMe, started, cancelled, this::notice);
            }
        }

        /** Runs on the main thread, unless this conversation has ended in the meantime. */
        private void ifCurrent(Runnable action) {
            Hub.MAIN.post(() -> {
                if (session == this) action.run();
            });
        }

        private void notice(String message) {
            ifCurrent(() -> Hub.state(Hub.state, message));
        }

        private void onLevel(double level) {
            Hub.send(Hub.put(Hub.event("level"), "level", Math.round(level * 100) / 100.0));
        }

        private void onLive(List<Heard> live) {
            mine = live;
            if (room != null) {
                mine = live.stream().filter(h -> h.language().equals(config.me())).collect(Collectors.toList());
                long now = SystemClock.elapsedRealtime();
                if (mine.isEmpty() || now - lastSent > 200) {  // Bluetooth is shared with the earphones
                    lastSent = now;
                    room.live(mine.isEmpty() ? new Heard(config.me(), "", "") : mine.get(mine.size() - 1));
                }
            }
            showLive();
        }

        void onTheirLive(String from, Heard heard) {
            if (heard.text().isEmpty()) theirs.remove(from);
            else theirs.put(from, heard);
            showLive();
        }

        private void showLive() {
            JSONArray all = new JSONArray();
            theirs.forEach((from, heard) -> all.put(json(heard, from, false)));
            for (Heard heard : mine) all.put(json(heard, "", heard.language().equals(config.me())));
            Hub.live(all);
        }

        private static JSONObject json(Heard heard, String from, boolean mine) {
            JSONObject json = Hub.put(Hub.put(new JSONObject(), "mine", mine), "from", from);
            Hub.put(json, "language", heard.language());
            Hub.put(json, "text", heard.text());
            return Hub.put(json, "translation", heard.translation());
        }
    }

    /** What the other phones say. Ignored once `closed`, because its threads may still be busy. */
    private final class Phones implements Room.Events {
        final String host;
        boolean closed;
        List<String> people = List.of();

        Phones(String host) {
            this.host = host;
        }

        private void run(Runnable action) {
            Hub.MAIN.post(() -> {
                if (!closed) action.run();
            });
        }

        @Override public void onWelcome(String hostLanguage, String otherLanguage) {
            run(() -> {
                Store store = new Store(TranslatorService.this);
                Config now = store.config();
                boolean known = Set.of(now.me(), now.others()).equals(Set.of(hostLanguage, otherLanguage));
                if (hostLanguage.equals(otherLanguage)) return;
                if (!known || !rejoining) {  // the host speaks one of them, so you probably speak the other
                    store.save(Hub.put(Hub.put(new JSONObject(), "me", otherLanguage), "others", hostLanguage));
                }
                rejoining = true;
                triesLeft = REJOIN_TRIES;
                newSession();
                if (session.config.sonioxKey().isEmpty()) room.askForKeys();
                Hub.phones(Hub.Phones.JOINED, people, "");
                if (listenAfterJoining) listen();
            });
        }

        @Override public void onPeople(List<String> names) {
            run(() -> {
                people = names;
                Hub.phones(host == null ? Hub.Phones.HOSTING : Hub.Phones.JOINED, names, "");
                if (session != null) {
                    session.theirs.keySet().retainAll(names);
                    session.showLive();
                }
            });
        }

        @Override public void onSaid(String from, Heard heard) {
            run(() -> {
                if (session == null) return;
                session.onTheirLive(from, new Heard("", "", ""));
                session.conversation.handleFrom(from, heard);
            });
        }

        @Override public void onLive(String from, Heard heard) {
            run(() -> {
                if (session != null) session.onTheirLive(from, heard);
            });
        }

        @Override public void onKeysWanted(Room.Peer guest) {
            Store store = new Store(TranslatorService.this);
            if (!Hub.wifi && !store.lendKey()) {  // showing someone the QR code already invites them
                guest.refuseKeys("Add your own Soniox key, or ask the other phone to share its account");
                return;
            }
            String key = store.config().sonioxKey();
            background.execute(() -> {
                try {
                    guest.lendKeys(Voice.temporaryKey(Voice.API_URL, key, "transcribe_websocket", LEND_SECONDS),
                            Voice.temporaryKey(Voice.API_URL, key, "tts_rt", LEND_SECONDS), LEND_SECONDS);
                } catch (java.io.IOException | RuntimeException e) {
                    guest.refuseKeys("The other phone could not share its account: " + Conversation.explain(e));
                }
            });
        }

        @Override public void onKeys(String listen, String speak, int seconds) {
            run(() -> {
                borrowedListen = listen;
                borrowedSpeak = speak;
                Hub.state(Hub.state, "");
                Hub.MAIN.postDelayed(() -> run(() -> room.askForKeys()), Math.max(60, seconds * 4L / 5) * 1000);
                if (waitingForKeys) listen();
            });
        }

        @Override public void onKeysRefused(String why) {
            run(() -> {
                waitingForKeys = false;
                Hub.state(Hub.state == Hub.State.CONNECTING ? Hub.State.MUTED : Hub.state, why);
            });
        }

        @Override public void onLost() {
            run(() -> {
                listenAfterJoining = !held && (Hub.state == Hub.State.LISTENING || Hub.state == Hub.State.CONNECTING);
                held = false;
                closed = true;
                end();
                room = null;
                Hub.state(Hub.State.MUTED, "");
                join(host);
            });
        }
    }

    private Sound sound;
    private Session session;
    private volatile boolean held;
    private PowerManager.WakeLock awake;
    private final ExecutorService background = Executors.newCachedThreadPool();

    // Several phones
    private volatile Room room;
    private Phones phones;
    private Closeable door;
    private volatile String borrowedListen = "";
    private volatile String borrowedSpeak = "";
    private boolean waitingForKeys;
    private boolean listenAfterJoining;
    private boolean rejoining;
    private int triesLeft;

    static Intent intent(Context context, String action) {
        return new Intent(context, TranslatorService.class).setAction(action);
    }

    @Override public void onCreate() {
        sound = new Sound(this);
        awake = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "translator:listening");
        awake.setReferenceCounted(false);
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(
                CHANNEL, "Listening", NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null || intent.getAction() == null ? STOP : intent.getAction();
        switch (action) {
            case LISTEN -> {
                held = intent.getBooleanExtra(HOLD, false);
                // Answering means the loudspeaker can stop. The text stays on the screen.
                if (held && session != null && sound.speakerBusy()) session.conversation.discardPending();
                listen();
            }
            case LOCK -> held = false;
            case RELEASE -> release();
            case MUTE -> {
                listenAfterJoining = false;
                mute("");
            }
            case CHANGED -> changed();
            case HOST -> host(intent.getBooleanExtra(WIFI, false));
            case JOIN -> {
                leave();
                Hub.wifi = intent.getBooleanExtra(WIFI, false);
                if (foreground()) {
                    triesLeft = 0;
                    Hub.state(Hub.State.MUTED, "");
                    join(intent.getStringExtra("address"));
                }
            }
            default -> stop();
        }
        return START_NOT_STICKY;
    }

    private void listen() {
        if (Hub.phones == Hub.Phones.JOINING) {
            foreground();
            return;
        }
        Config config = room == null ? new Store(this).config() : session.config;
        if (room == null && session != null && !session.config.equals(config)) end();
        Hub.state(Hub.State.CONNECTING, "");
        if (!foreground()) return;
        boolean borrows = phones != null && phones.host != null && config.sonioxKey().isEmpty();
        waitingForKeys = borrows && borrowedListen.isEmpty();
        if (waitingForKeys) {
            room.askForKeys();  // listens as soon as they arrive
            return;
        }
        String problem = borrows ? null : config.problem();
        if (problem != null) {
            if (room == null) stop();
            Hub.state(room == null ? Hub.State.OFF : Hub.State.MUTED, problem);
            return;
        }
        awake.acquire();
        if (session == null) session = new Session(config);
        session.openMic();
    }

    private void release() {
        held = false;
        waitingForKeys = false;
        listenAfterJoining = false;
        if (session == null) {  // it never started
            if (Hub.state == Hub.State.OFF) stopSelf();
            else if (Hub.state == Hub.State.CONNECTING) mute("");
            return;
        }
        if (Hub.state == Hub.State.MUTED) return;  // it failed while the button was held
        session.finishMic();
        if (room == null) awake.acquire(60_000);  // enough for the last words
        Hub.state(Hub.State.MUTED, "");
        showNotification();
    }

    private void mute(String notice) {
        held = false;
        waitingForKeys = false;
        if (room == null) end();
        else if (session != null) session.closeMic();
        Hub.state(Hub.State.MUTED, notice);
        foreground();
    }

    /** Uses new settings from now on. */
    private void changed() {
        if (Hub.phones == Hub.Phones.JOINING) return;
        boolean listening = Hub.state == Hub.State.LISTENING || Hub.state == Hub.State.CONNECTING;
        if (room != null) room.rename(myName());
        if (session != null && session.config.equals(wantedConfig())) return;  // only the name changed
        if (room != null && session != null) newSession();
        if (listening) listen();
        else if (room == null) stop();
    }

    private Config wantedConfig() {
        Config config = new Store(this).config();
        return room != null && config.sonioxKey().isEmpty() ? config.borrowing() : config;
    }

    /** Your name from Settings, or else the phone's name. */
    private String myName() {
        String name = new Store(this).name();
        if (!name.isEmpty()) return name;
        if (!Hub.wifi) return new Bluetooth(this).name();
        name = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        return name == null || name.isBlank() ? Build.MODEL : name;
    }

    private void newSession() {
        if (session != null) session.close();
        Config config = wantedConfig();
        session = new Session(config);
        session.showLive();
        Hub.send(Hub.put(Hub.put(Hub.event("pair"), "me", config.me()), "others", config.others()));
    }

    // Several phones

    private void host(boolean wifi) {
        leave();
        Hub.wifi = wifi;
        if (!foreground()) return;
        Config config = new Store(this).config();
        String problem = config.problem();
        try {
            if (problem != null) throw new java.io.IOException(problem);
            Phones events = new Phones(null);
            Room hosted = Room.host(myName(), config.me(), config.others(), events);
            Consumer<Room.Link> letIn = phone -> {
                try {
                    hosted.add(phone);
                } catch (java.io.IOException e) {
                    // it left again
                }
            };
            Runnable ended = () -> events.run(() -> {
                stop();
                Hub.phones(Hub.Phones.OFF, List.of(), wifi ? "The room was closed" : "Bluetooth was turned off");
            });
            if (wifi) {
                ServerSocket opened = Wifi.open();
                byte[] secret = Wifi.Invite.newSecret();
                door = opened;
                Wifi.host(opened, secret, letIn, ended);
                invite(events, opened.getLocalPort(), secret);
            } else {
                door = new Bluetooth(this).host(letIn, ended);
            }
            phones = events;
            room = hosted;
        } catch (java.io.IOException | RuntimeException e) {
            stop();
            Hub.phones(Hub.Phones.OFF, List.of(), Conversation.explain(e));
            return;
        }
        awake.acquire();
        newSession();
        Hub.phones(Hub.Phones.HOSTING, List.of(), "");
        Hub.state(Hub.State.MUTED, "");
        showNotification();
    }

    /** Keeps the QR code right when the phone changes its Wi-Fi or turns on its hotspot. */
    private void invite(Phones events, int port, byte[] secret) {
        List<String> addresses = Wifi.addresses(mobileConnections());
        String invite = addresses.isEmpty() ? "" : new Wifi.Invite(addresses, port, secret).link();
        if (!invite.equals(Hub.invite)) {
            Hub.invite = invite;
            if (Hub.phones == Hub.Phones.HOSTING) Hub.send(Hub.phonesEvent());
        }
        Hub.MAIN.postDelayed(() -> events.run(() -> invite(events, port, secret)), LOOK_AGAIN_MS);
    }

    /** Other phones cannot reach this one over its mobile network. */
    private Set<String> mobileConnections() {
        ConnectivityManager networks = getSystemService(ConnectivityManager.class);
        Set<String> names = new HashSet<>();
        for (Network n : networks.getAllNetworks()) {
            NetworkCapabilities kind = networks.getNetworkCapabilities(n);
            LinkProperties link = networks.getLinkProperties(n);
            if (kind != null && link != null && link.getInterfaceName() != null
                    && kind.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) names.add(link.getInterfaceName());
        }
        return names;
    }

    /** Android may prefer mobile data when a hotspot has no internet, so this also tries Wi-Fi itself. */
    private List<SocketFactory> waysOut() {
        ConnectivityManager networks = getSystemService(ConnectivityManager.class);
        List<SocketFactory> ways = new ArrayList<>();
        for (Network n : networks.getAllNetworks()) {
            NetworkCapabilities kind = networks.getNetworkCapabilities(n);
            if (kind != null && kind.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && !kind.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) ways.add(n.getSocketFactory());
        }
        ways.add(SocketFactory.getDefault());
        return ways;
    }

    private Room.Link connect(String address) throws java.io.IOException {
        if (!Hub.wifi) return new Bluetooth(this).join(address);
        Wifi.Invite invite = Wifi.Invite.parse(address);
        if (invite == null) throw new java.io.IOException("That is not a room code");
        return Wifi.join(invite, waysOut());
    }

    private void join(String address) {
        Phones events = new Phones(address);
        phones = events;
        awake.acquire();
        Hub.phones(Hub.Phones.JOINING, List.of(), "");
        background.execute(() -> {
            try {
                Room.Link link = connect(address);
                Hub.MAIN.post(() -> {
                    try {
                        if (events.closed) link.close();
                        else room = Room.join(myName(), link, events);
                    } catch (java.io.IOException e) {
                        events.run(() -> notJoined(address, e));
                    }
                });
            } catch (java.io.IOException | RuntimeException e) {
                events.run(() -> notJoined(address, e));
            }
        });
    }

    private void notJoined(String address, Exception why) {
        if (triesLeft-- > 0) {
            phones.closed = true;
            Phones waiting = phones = new Phones(address);
            Hub.MAIN.postDelayed(() -> waiting.run(() -> join(address)), 3000);
            return;
        }
        stop();
        Hub.phones(Hub.Phones.OFF, List.of(), Conversation.explain(why));
    }

    /** Ends the connection to other phones, if there is one. */
    private void leave() {
        end();
        held = false;
        if (phones != null) phones.closed = true;
        phones = null;
        if (door != null) {
            try {
                door.close();
            } catch (java.io.IOException e) {
                // closed already
            }
            door = null;
        }
        if (room != null) room.close();
        room = null;
        borrowedListen = "";
        borrowedSpeak = "";
        waitingForKeys = false;
        listenAfterJoining = false;
        rejoining = false;
        Hub.invite = "";
        Hub.phones(Hub.Phones.OFF, List.of(), "");
    }

    private String listenKey(Config config) {
        return config.sonioxKey().isEmpty() ? borrowedListen : config.sonioxKey();
    }

    private String speakKey(Config config) throws java.io.IOException {
        String key = config.sonioxKey().isEmpty() ? borrowedSpeak : config.sonioxKey();
        if (key.isEmpty()) throw new java.io.IOException("No Soniox key to speak with. Read it here instead");
        return key;
    }

    private void stop() {
        leave();
        Hub.state(Hub.State.OFF, "");
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void end() {
        Session ending = session;
        session = null;
        if (ending != null) ending.close();
        if (awake.isHeld()) awake.release();
        Hub.live(new JSONArray());
    }

    /** Android only allows the microphone in the background with a notification. */
    private boolean foreground() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION, notification());
            }
            return true;
        } catch (RuntimeException e) {  // not allowed from the background, or without the permission
            stop();
            Hub.state(Hub.State.OFF, "Open the app to start listening");
            return false;
        }
    }

    private void showNotification() {
        getSystemService(NotificationManager.class).notify(NOTIFICATION, notification());
    }

    private Notification notification() {
        boolean muted = Hub.state == Hub.State.MUTED;
        String title = switch (Hub.state) {
            case MUTED -> "Muted";
            case CONNECTING -> "Connecting";
            default -> "Listening";
        };
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(muted ? room != null ? "You still hear the other phones" : "No sound is being sent" : "Sound around you is being translated")
                .setContentIntent(open).setOngoing(true).setCategory(Notification.CATEGORY_SERVICE)
                .addAction(action(muted ? "Listen" : "Mute", muted ? LISTEN : MUTE))
                .addAction(action("Stop", STOP)).build();
    }

    private Notification.Action action(String label, String action) {
        return new Notification.Action.Builder((Icon) null, label, PendingIntent.getService(this, 0,
                intent(this, action), PendingIntent.FLAG_IMMUTABLE)).build();
    }

    /** Swiping the app away means you are done. */
    @Override public void onTaskRemoved(Intent root) {
        stop();
    }

    @Override public void onDestroy() {
        String problem = Hub.phonesEvent().optString("problem");
        leave();
        Hub.phones(Hub.Phones.OFF, List.of(), problem);
        background.shutdown();
        Hub.state(Hub.State.OFF, Hub.notice);
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
