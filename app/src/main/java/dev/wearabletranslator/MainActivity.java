package dev.wearabletranslator;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Shows the page in assets/ui and carries messages between it and the service. */
public final class MainActivity extends Activity {
    static final String PAGE = "file:///android_asset/ui/index.html";
    private final ExecutorService background = Executors.newSingleThreadExecutor();
    private WebView web;
    private Store store;
    private AudioManager audio;
    private JSONObject pageInsets;
    private Intent afterPermission;
    private static final int SCAN = 1;
    private boolean pairedWanted;

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { sendEarphones(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { sendEarphones(); }
    };

    @SuppressLint("SetJavaScriptEnabled")  // only ever runs the page inside the app
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        store = new Store(this);
        audio = getSystemService(AudioManager.class);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        web = new WebView(this);
        web.setBackgroundColor(getColor(R.color.background));
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setBlockNetworkLoads(true);
        web.getSettings().setTextZoom(100);  // the page has its own text size control
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if ("https".equals(request.getUrl().getScheme())) open(request.getUrl());
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(getColor(R.color.background));
        frame.addView(web);
        if (Build.VERSION.SDK_INT >= 30) edgeToEdge(frame);
        setContentView(frame);
        Hub.attach(this::toPage);
        web.loadUrl(PAGE);
        audio.registerAudioDeviceCallback(devices, Hub.MAIN);
    }

    /**
     * The page fills the whole screen, so its two halves are equal, and keeps its text clear of
     * the system bars itself. Only the keyboard makes the page smaller.
     */
    @android.annotation.TargetApi(30)
    private void edgeToEdge(View frame) {
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom;
            view.setPadding(0, 0, 0, keyboard);
            float density = getResources().getDisplayMetrics().density;
            pageInsets = Hub.event("insets");
            Hub.put(pageInsets, "top", Math.round(bars.top / density));
            Hub.put(pageInsets, "bottom", keyboard > 0 ? 0 : Math.round(bars.bottom / density));
            Hub.put(pageInsets, "side", Math.round(Math.max(bars.left, bars.right) / density));
            toPage(pageInsets);
            return WindowInsets.CONSUMED;
        });
    }

    /** The bottom of the page is always blue, so only the icons at the top ever change. */
    private void barIcons(boolean dark) {
        if (Build.VERSION.SDK_INT < 30) return;
        WindowInsetsController bars = getWindow().getInsetsController();
        int top = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
        if (bars != null) {
            bars.setSystemBarsAppearance(dark ? top : 0,
                    top | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
    }

    @Override protected void onDestroy() {
        audio.unregisterAudioDeviceCallback(devices);
        if (!isChangingConfigurations()) Hub.attach(null);
        background.shutdown();
        web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        web.evaluateJavascript("window.back && window.back()", handled -> {
            if (!"true".equals(handled)) moveTaskToBack(true);  // keeps listening
        });
    }

    private void open(Uri link) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, link));
        } catch (android.content.ActivityNotFoundException e) {
            // no browser on this phone
        }
    }

    private void toPage(JSONObject event) {
        if ("state".equals(event.optString("type"))) keepScreenOn();
        web.evaluateJavascript("window.receive && window.receive(" + event + ")", null);
    }

    private void keepScreenOn() {
        boolean on = Hub.state == Hub.State.LISTENING || Hub.state == Hub.State.CONNECTING;
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void sendEarphones() {
        Hub.send(Hub.put(Hub.event("earphones"), "on", Sound.earphones(audio) != null));
    }

    /** Everything the page needs. It learns which keys exist, never what they are. */
    private void sendSettings(String type) {
        Config config = store.config();
        JSONObject event = Hub.event(type);
        Hub.put(event, "me", config.me());
        Hub.put(event, "others", config.others());
        Hub.put(event, "service", config.service());
        Hub.put(event, "myVoice", config.myVoice());
        Hub.put(event, "theirVoice", config.theirVoice());
        Hub.put(event, "speakerForMe", config.speakerForMe());
        Hub.put(event, "lendKey", store.lendKey());
        Hub.put(event, "name", store.name());
        JSONObject keys = new JSONObject();
        Hub.put(keys, "soniox", !config.sonioxKey().isEmpty());
        Hub.put(keys, "claude", !config.claudeKey().isEmpty());
        Hub.put(keys, "openai", !config.openaiKey().isEmpty());
        Hub.put(event, "keys", keys);
        try {
            Hub.put(event, "catalog", new JSONObject(store.catalog()));
        } catch (JSONException e) {
            Hub.put(event, "catalog", new JSONObject());
        }
        if (type.equals("hello")) {
            Hub.put(event, "lines", Hub.linesJson());
            Hub.put(event, "live", Hub.liveJson());
            Hub.put(event, "earphones", Sound.earphones(audio) != null);
        }
        Hub.send(event);
    }

    private final class Bridge {
        @JavascriptInterface public void send(String type, String json) {
            Hub.MAIN.post(() -> {
                if (isDestroyed()) return;
                try {
                    onMessage(type, new JSONObject(json));
                } catch (JSONException e) {
                    throw new IllegalArgumentException(e);
                }
            });
        }
    }

    private void onMessage(String type, JSONObject message) {
        switch (type) {
            case "ready" -> {
                if (pageInsets != null) toPage(pageInsets);
                sendSettings("hello");
                Hub.send(Hub.phonesEvent());
                Hub.send(Hub.stateEvent());
            }
            case "bars" -> barIcons(message.optBoolean("dark"));
            case "listen" -> startWithMic(TranslatorService.intent(this, TranslatorService.LISTEN)
                    .putExtra(TranslatorService.HOLD, message.optBoolean("hold")));
            case "release" -> {
                // The button was let go to answer Android's question about the microphone.
                if (afterPermission != null && TranslatorService.LISTEN.equals(afterPermission.getAction())) {
                    afterPermission = null;
                } else {
                    startService(TranslatorService.intent(this, TranslatorService.RELEASE));
                }
            }
            case "lock" -> startService(TranslatorService.intent(this, TranslatorService.LOCK));
            case "buzz" -> web.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            case "host" -> startWithMic(TranslatorService.intent(this, TranslatorService.HOST)
                    .putExtra(TranslatorService.WIFI, message.optBoolean("wifi")));
            case "scan" -> startActivityForResult(new Intent(this, ScanActivity.class), SCAN);
            case "wifi" -> startActivity(new Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS));
            case "join" -> startWithMic(TranslatorService.intent(this, TranslatorService.JOIN)
                    .putExtra("address", message.optString("address")));
            case "paired" -> {
                pairedWanted = true;
                if (message.optBoolean("ask") && Build.VERSION.SDK_INT >= 31 && !bluetoothAllowed()) {
                    requestPermissions(new String[] {Manifest.permission.BLUETOOTH_CONNECT}, 2);
                } else {
                    sendPaired();
                }
            }
            case "bluetooth" -> startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
            case "mute" -> startService(TranslatorService.intent(this, TranslatorService.MUTE));
            case "stop" -> startService(TranslatorService.intent(this, TranslatorService.STOP));
            case "clear" -> Hub.clear();
            case "save" -> {
                store.save(message);
                sendSettings("settings");
                if (Hub.state != Hub.State.OFF) {
                    startService(TranslatorService.intent(this, TranslatorService.CHANGED));
                }
            }
            case "key" -> saveKey(message.optString("name"), message.optString("value").trim());
            default -> throw new IllegalArgumentException(type);
        }
    }

    private void saveKey(String name, String value) {
        try {
            store.saveKey(name, value);
        } catch (GeneralSecurityException e) {
            keyResult(name, "This phone could not store the key safely");
            return;
        }
        if (Hub.state == Hub.State.OFF) Hub.state(Hub.State.OFF, "");  // it may have asked for this key
        sendSettings("settings");
        if (value.isEmpty() || !name.equals("soniox")) {
            keyResult(name, "");
            return;
        }
        background.execute(() -> {
            String problem = "";
            try {
                JSONObject catalog = Voice.catalog(Voice.API_URL, value);
                if (catalog.optJSONArray("languages").length() > 1) store.catalog(catalog.toString());
            } catch (IOException | RuntimeException e) {
                problem = "Saved, but not checked: " + Conversation.explain(e);
            }
            String result = problem;
            Hub.MAIN.post(() -> {
                if (isDestroyed()) return;
                sendSettings("settings");
                keyResult(name, result);
            });
        });
    }

    private void keyResult(String name, String problem) {
        Hub.send(Hub.put(Hub.put(Hub.event("key"), "name", name), "problem", problem));
    }

    /** Asks for the permissions first if needed, then sends this to the service. */
    private void startWithMic(Intent service) {
        List<String> missing = new ArrayList<>();
        if (!granted(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO);
        if (needsBluetooth(service) && !bluetoothAllowed()) {
            missing.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (missing.isEmpty()) {
            startForegroundService(service);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        afterPermission = service;
        requestPermissions(missing.toArray(new String[0]), 1);
    }

    private static boolean needsBluetooth(Intent service) {
        return !TranslatorService.LISTEN.equals(service.getAction())
                && !service.getBooleanExtra(TranslatorService.WIFI, false);
    }

    /** The room's QR code was scanned. */
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != SCAN || result != RESULT_OK || data == null) return;
        Hub.send(Hub.event("scanned"));
        startWithMic(TranslatorService.intent(this, TranslatorService.JOIN)
                .putExtra(TranslatorService.WIFI, true).putExtra("address", data.getStringExtra(ScanActivity.LINK)));
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean bluetoothAllowed() {
        return Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        sendPaired();
        Intent next = afterPermission;
        afterPermission = null;
        if (results.length == 0 || next == null) return;  // interrupted
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            Hub.state(Hub.state, "Allow the microphone in Android's app settings to translate speech");
        } else if (!needsBluetooth(next) || bluetoothAllowed()) {
            startForegroundService(next);
        }
    }

    /** The phones you could join. Also tells the page what is still missing. */
    private void sendPaired() {
        JSONObject event = Hub.put(Hub.event("paired"), "allowed", bluetoothAllowed());
        JSONArray list = new JSONArray();
        if (bluetoothAllowed()) {
            Bluetooth bluetooth = new Bluetooth(this);
            Hub.put(event, "on", bluetooth.on());
            Hub.put(event, "name", bluetooth.name());
            for (Bluetooth.Phone phone : bluetooth.paired()) {
                list.put(Hub.put(Hub.put(new JSONObject(), "name", phone.name()), "address", phone.address()));
            }
        }
        Hub.send(Hub.put(event, "phones", list));
    }

    /** You may just have paired a phone in Android's settings. */
    @Override protected void onResume() {
        super.onResume();
        if (pairedWanted) sendPaired();
    }
}
