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
        waitForPage("document.querySelector('#you .status').innerText", "Tap to start");
        device.runOnMainSync(() -> Hub.show(new Line(Hub.nextId(), false, "", "lt", "sk", "Laba diena",
                "Dobr\u00fd de\u0148", Line.Status.DONE)));
        waitForPage("document.getElementById('say-me').innerText", "Dobr\u00fd de\u0148");
        waitForPage("document.getElementById('say-others').innerText", "Laba diena");
    }

    @Test public void theHalvesAreEqual() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Tap to start");
        waitForPage("getComputedStyle(document.documentElement).getPropertyValue('--top') !== '0px'", "true");
        String halves = "[...document.querySelectorAll('.half')].map(h => Math.round(h.getBoundingClientRect().height))";
        assertEquals("true", page("(h => Math.abs(h[0] - h[1]) <= 1 && Math.abs(h[0] + h[1] - innerHeight) <= 1)(" + halves + ")"));
        double page = Double.parseDouble(page("innerHeight * devicePixelRatio"));
        assertEquals("the page fills the screen", activity.getWindow().getDecorView().getHeight(), page, 4);
    }

    @Test public void theServiceExplainsAMissingKey() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Tap to start");
        context.startForegroundService(TranslatorService.intent(context, TranslatorService.LISTEN));
        waitForPage("document.querySelector('#you .status').innerText", "Add your Soniox key");
        page("Android.send('key', JSON.stringify({name: 'claude', value: 'x'}))");
        waitForPage("document.querySelector('#you .status').innerText", "Tap to start");
    }

    /** An emulator may have no Bluetooth. Then the app has to say so. */
    @Test public void otherPhonesCanBeAwaited() throws Exception {
        waitForPage("document.querySelector('#you .status').innerText", "Tap to start");
        new Store(context).saveKey("soniox", "not a real key");
        page("document.getElementById('to-many').click()");
        try {
            waitForPage("document.getElementById('connect').innerText", "A phone and earphones");
            Thread.sleep(1000);  // leaving the other mode stops the service first
            page("Android.send('host', '{}')");
            waitForPage("/Waiting for the other phones|Turn on Bluetooth/.test(document.getElementById('connect').innerText)", "true");
            page("Android.send('stop', '{}')");
            waitForPage("document.getElementById('connect').innerText", "A phone and earphones");
        } finally {
            page("document.getElementById('to-one').click()");
        }
        waitForPage("document.querySelector('#you .status').innerText", "Tap to start");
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
