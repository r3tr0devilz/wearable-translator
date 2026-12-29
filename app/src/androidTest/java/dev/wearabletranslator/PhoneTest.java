package dev.wearabletranslator;

import static org.junit.Assert.*;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.view.ViewGroup;
import android.webkit.WebView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;

/** The parts that need a real Android: the screen, key storage, sound and the service. */
@RunWith(AndroidJUnit4.class)
public class PhoneTest {
    @Rule public final GrantPermissionRule mic = GrantPermissionRule.grant(
            Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT);
    private final Instrumentation device = InstrumentationRegistry.getInstrumentation();
    private final Context context = device.getTargetContext();
    private Activity activity;

    @Before public void open() throws Exception {
        for (String key : Store.KEYS) new Store(context).saveKey(key, "");
        device.runOnMainSync(() -> {
            Hub.state(Hub.State.OFF, "");
            Hub.clear();
        });
        activity = device.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @After public void close() {
        activity.finish();
        device.waitForIdleSync();
    }

    private String page(String script) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        device.runOnMainSync(() -> ((WebView) ((ViewGroup) ((ViewGroup) activity.findViewById(android.R.id.content))
                .getChildAt(0)).getChildAt(0)).evaluateJavascript(script, result::complete));
        return result.get(20, TimeUnit.SECONDS);
    }

    private void waitForPage(String script, String part) throws Exception {
        String last = "";
        for (int i = 0; i < 100; i++) {
            last = page(script);
            if (last != null && last.contains(part)) return;
            Thread.sleep(200);
        }
        fail(script + " stayed " + last);
    }

    @Test public void theScreenShowsAConversation() throws Exception {
        waitForPage("document.getElementById('lang-me').innerText", "Sloven");
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
        device.runOnMainSync(() -> Hub.show(new Line(Hub.nextId(), false, "", "lt", "sk", "Laba diena",
                "Dobr\u00fd de\u0148", Line.Status.DONE)));
        waitForPage("document.getElementById('say-me').innerText", "Dobr\u00fd de\u0148");
        waitForPage("document.getElementById('say-others').innerText", "Laba diena");
    }

    @Test public void theHalvesAreEqual() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
        waitForPage("getComputedStyle(document.documentElement).getPropertyValue('--top') !== '0px'", "true");
        String halves = "[...document.querySelectorAll('.half')].map(h => Math.round(h.getBoundingClientRect().height))";
        assertEquals("true", page("(h => Math.abs(h[0] - h[1]) <= 1 && Math.abs(h[0] + h[1] + document.querySelector('nav').offsetHeight - innerHeight) <= 1)(" + halves + ")"));
        double page = Double.parseDouble(page("innerHeight * devicePixelRatio"));
        assertEquals("the page fills the screen", activity.getWindow().getDecorView().getHeight(), page, 4);
    }

    @Test public void theServiceExplainsAMissingKey() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
        context.startForegroundService(TranslatorService.intent(context, TranslatorService.LISTEN));
        waitForPage("document.querySelector('#you .status').innerText", "Add your Soniox key");
        page("Android.send('key', JSON.stringify({name: 'claude', value: 'x'}))");
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
    }

    /** Soniox refuses this key, which must not leave the microphone on or crash the service. */
    @Test public void lettingGoClosesTheMicrophone() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
        new Store(context).saveKey("soniox", "not a real key");
        page("Android.send('listen', '{\"hold\":true}')");
        waitUntil(() -> Hub.state != Hub.State.OFF);
        page("Android.send('release', '{}')");
        waitUntil(() -> Hub.state == Hub.State.MUTED);
        Thread.sleep(1500);
        assertEquals(Hub.State.MUTED, Hub.state);
        page("Android.send('stop', '{}')");
        waitUntil(() -> Hub.state == Hub.State.OFF);
    }

    private static void waitUntil(java.util.function.BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 100 && !done.getAsBoolean(); i++) Thread.sleep(100);
        assertTrue("state " + Hub.state, done.getAsBoolean());
    }

    /** An emulator may have no Bluetooth. Then the app has to say so. */
    @Test public void otherPhonesCanBeAwaited() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
        new Store(context).saveKey("soniox", "not a real key");
        page("document.getElementById('tab-phones').click()");
        try {
            waitForPage("document.getElementById('phones').innerText", "Use Bluetooth instead");
            page("document.getElementById('blue').click()");
            page("Android.send('host', '{}')");
            waitForPage("/Waiting for the other phones|Turn on Bluetooth/.test(document.getElementById('phones').innerText)", "true");
            page("Android.send('stop', '{}')");
            waitForPage("document.getElementById('phones').innerText", "A phone and earphones");
        } finally {
            page("document.getElementById('tab-talk').click()");
        }
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
    }

    /** Another phone joins this one's room with the text of its QR code. */
    @Test public void aRoomIsJoinedWithItsCode() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
        new Store(context).saveKey("soniox", "not a real key");
        page("Android.send('ready', '{}')");
        page("document.getElementById('tab-phones').click()");
        try {
            waitForPage("document.getElementById('phones').innerText", "Start a room");
            page("document.getElementById('room').click()");
            waitForPage("!!document.querySelector('.qr svg')", "true");
            BlockingQueue<String> heard = new LinkedBlockingQueue<>();
            Room guest = Room.join("Ona", Wifi.join(Wifi.Invite.parse(Hub.invite),
                    List.of(javax.net.SocketFactory.getDefault())), new Room.Events() {
                public void onWelcome(String a, String b) { heard.add("welcome " + a + " " + b); }
                public void onPeople(List<String> names) { }
                public void onSaid(String from, Heard what) { }
                public void onLive(String from, Heard what) { }
                public void onKeysWanted(Room.Peer who) { }
                public void onKeys(String listen, String speak, int seconds) { }
                public void onKeysRefused(String why) { heard.add("refused"); }
                public void onLost() { heard.add("lost"); }
            });
            assertEquals("welcome sk lt", heard.poll(10, TimeUnit.SECONDS));
            waitForPage("document.getElementById('phones').innerText", "Ona");
            guest.say(new Heard("lt", "Labas", "Ahoj"));
            page("document.getElementById('tab-chat').click()");
            waitForPage("document.getElementById('log').innerText", "Labas");
            page("document.getElementById('tab-phones').click()");
            guest.askForKeys();  // it tries to share the key, which Soniox refuses
            assertEquals("refused", heard.poll(30, TimeUnit.SECONDS));
            page("Android.send('stop', '{}')");
            assertEquals("lost", heard.poll(10, TimeUnit.SECONDS));
            guest.close();
            waitForPage("document.getElementById('phones').innerText", "Start a room");
        } finally {
            page("Android.send('clear', '{}')");
            page("document.getElementById('tab-talk').click()");
        }
        waitForPage("document.querySelector('#you .status').innerText", "Hold to talk");
    }

    /** With or without a camera in the emulator, scanning has to open and close properly. */
    @Test public void theScannerOpens() throws Exception {
        device.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.CAMERA);
        Activity scanner = device.startActivitySync(new android.content.Intent(context, ScanActivity.class)
                .setFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        Thread.sleep(3000);
        assertFalse(scanner.isFinishing());
        scanner.finish();
        device.waitForIdleSync();
    }

    @Test public void keysAreEncrypted() throws Exception {
        Store store = new Store(context);
        store.saveKey("claude", "secret-\u017e");
        assertEquals("secret-\u017e", new Store(context).key("claude"));
        String saved = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("key-claude", "");
        assertFalse(saved.isEmpty() || saved.contains("secret"));
        store.save(new JSONObject().put("others", "de"));
        assertEquals("de", store.config().others());
        store.save(new JSONObject().put("others", "lt").put("name", " Ona "));
        assertEquals("Ona", new Store(context).name());
        store.save(new JSONObject().put("name", ""));
        assertEquals("", store.name());
    }

    @Test public void recordsAndPlays() throws Exception {
        Sound sound = new Sound(context);
        CountDownLatch chunks = new CountDownLatch(10);
        AtomicReference<String> error = new AtomicReference<>();
        try (Sound.Mic microphone = sound.new Mic(pcm -> chunks.countDown(), level -> { }, error::set)) {
            microphone.start();
            assertTrue("no sound from the microphone: " + error.get(), chunks.await(15, TimeUnit.SECONDS));
        }
        AtomicBoolean started = new AtomicBoolean();
        long before = System.nanoTime();
        sound.play(new ByteArrayInputStream(new byte[Voice.RATE * 2]), false, () -> started.set(true),
                () -> false, notice -> { });
        assertTrue(started.get());
        assertTrue("ended too early", System.nanoTime() - before > 700_000_000L);  // one second of sound
    }
}
