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
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.List;
import okhttp3.Response;

/** Keeps translating with the screen locked. Its notification can mute and stop it. */
public final class TranslatorService extends Service {
    static final String LISTEN = "listen";
    static final String MUTE = "mute";
    static final String STOP = "stop";
    private static final String CHANNEL = "listening";
    private static final int NOTIFICATION = 1;

    /** One stretch of listening. Muting ends it and listening again starts a new one. */
    private final class Session implements Listener.Events {
        final Config config;
        final Conversation conversation;
        final Listener listener;
        final Sound.Mic mic;

        Session(Config config) {
            this.config = config;
            conversation = new Conversation(config, Hub.nextId(),
                    (heard, target, earlier) -> TextTranslator.translate(config, heard, target, earlier),
                    this::speak, line -> Hub.MAIN.post(() -> Hub.show(line)), this::notice,
                    SystemClock::elapsedRealtime);
            listener = new Listener(config, Listener.URL, this);
            mic = sound.new Mic(listener::push, this::onLevel, this::onFailed);
        }

        void start() {
            listener.start();
            mic.start();
        }

        void close() {
            mic.close();
            listener.stop();
            conversation.close();
        }

        private void speak(String text, String language, boolean toMe, Runnable started,
                           java.util.function.BooleanSupplier cancelled) throws java.io.IOException {
            if (toMe && !config.speakerForMe() && !sound.hasEarphones()) return;  // read it instead
            try (Response voice = Voice.speak(Voice.TTS_URL, config.sonioxKey(), text, language,
                    toMe ? config.myVoice() : config.theirVoice())) {
                sound.play(voice.body().byteStream(), toMe, started, cancelled, this::notice);
            }
        }

        /** Runs on the main thread, unless this session has ended in the meantime. */
        private void ifCurrent(Runnable action) {
            Hub.MAIN.post(() -> {
                if (session == this) action.run();
            });
        }

        private void notice(String message) {
            ifCurrent(() -> Hub.state(Hub.state, message));
        }

        private void onLevel(double level) {
            ifCurrent(() -> Hub.send(Hub.put(Hub.event("level"), "level", Math.round(level * 100) / 100.0)));
        }

        @Override public void onHeard(Heard heard) {
            ifCurrent(() -> conversation.handle(heard));
        }

        @Override public void onLive(List<Heard> live) {
            ifCurrent(() -> Hub.live(live));
        }

        @Override public void onConnected(boolean connected) {
            ifCurrent(() -> {
                Hub.state(connected ? Hub.State.LISTENING : Hub.State.CONNECTING, "");
                showNotification();
            });
        }

        @Override public void onFailed(String message) {
            ifCurrent(() -> mute(message));
        }
    }

    private Sound sound;
    private Session session;
    private PowerManager.WakeLock awake;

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
        String action = intent == null ? STOP : intent.getAction();
        if (LISTEN.equals(action)) listen();
        else if (MUTE.equals(action)) mute("");
        else stop();
        return START_NOT_STICKY;
    }

    private void listen() {
        end();
        Config config = new Store(this).config();
        Hub.state(Hub.State.CONNECTING, "");
        if (!foreground()) return;
        String problem = config.problem();
        if (problem != null) {
            stop();
            Hub.state(Hub.State.OFF, problem);
            return;
        }
        awake.acquire();
        session = new Session(config);
        session.start();
    }

    private void mute(String notice) {
        end();
        Hub.state(Hub.State.MUTED, notice);
        foreground();
    }

    private void stop() {
        end();
        Hub.state(Hub.State.OFF, "");
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void end() {
        Session ending = session;
        session = null;
        if (ending != null) ending.close();
        if (awake.isHeld()) awake.release();
        Hub.live(List.of());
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
                .setContentText(muted ? "No sound is being sent" : "Sound around you is being translated")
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
        end();
        Hub.state(Hub.State.OFF, Hub.notice);
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
