package dev.wearabletranslator;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.util.List;

/** Reads the QR code of a room. Pictures stay in memory and are never saved or sent. */
@SuppressWarnings("deprecation")  // the old camera API needs no library and is enough for a QR code
public final class ScanActivity extends Activity implements TextureView.SurfaceTextureListener {
    static final String LINK = "link";
    private static final String HELP = "Point the camera at the code on the other phone";

    private TextureView view;
    private TextView text;
    private HandlerThread thread;
    private Handler worker;
    /** Only used on the worker thread. */
    private Camera camera;
    private boolean asked;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        asked = saved != null;
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        view = new TextureView(this);
        view.setSurfaceTextureListener(this);
        frame.addView(view);

        int gap = dp(20);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(gap, gap, gap, gap);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(Color.rgb(0x17, 0x15, 0x1c));
        shape.setCornerRadius(dp(24));
        box.setBackground(shape);
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setTextSize(18);
        text.setText(HELP);
        text.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(text);
        Button cancel = new Button(this);
        cancel.setText(android.R.string.cancel);
        cancel.setAllCaps(false);
        cancel.setMinHeight(dp(48));
        cancel.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams below = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        below.topMargin = dp(12);
        box.addView(cancel, below);
        FrameLayout clear = new FrameLayout(this);  // keeps the box away from the system bars
        clear.setFitsSystemWindows(true);
        FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        bottom.setMargins(gap, gap, gap, gap);
        clear.addView(box, bottom);
        frame.addView(clear);
        setContentView(frame);
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }

    @Override protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!asked) {
                asked = true;
                requestPermissions(new String[] {Manifest.permission.CAMERA}, 1);
            } else {
                text.setText("Allow the camera in Android's app settings to scan a code");
            }
            return;
        }
        text.setText(HELP);
        thread = new HandlerThread("camera");
        thread.start();
        worker = new Handler(thread.getLooper());
        if (view.isAvailable()) start(view.getSurfaceTexture());
    }

    @Override protected void onPause() {
        super.onPause();
        if (worker == null) return;
        worker.post(this::stop);
        thread.quitSafely();
        worker = null;
    }

    private void start(SurfaceTexture surface) {
        if (worker == null) return;
        int rotation = switch (getDisplay(this).getRotation()) {
            case Surface.ROTATION_90 -> 90;
            case Surface.ROTATION_180 -> 180;
            case Surface.ROTATION_270 -> 270;
            default -> 0;
        };
        worker.post(() -> open(surface, rotation));
    }

    private static android.view.Display getDisplay(Activity activity) {
        return activity.getWindowManager().getDefaultDisplay();
    }

    private void open(SurfaceTexture surface, int rotation) {
        if (camera != null) return;
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras() && camera == null; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) camera = Camera.open(i);
            }
            if (camera == null) throw new IOException("no camera");
            Camera.Parameters settings = camera.getParameters();
            Camera.Size best = null;
            for (Camera.Size s : settings.getSupportedPreviewSizes()) {
                if (best == null || Math.abs(s.width * s.height - 1280 * 720) < Math.abs(best.width * best.height - 1280 * 720)) best = s;
            }
            settings.setPreviewSize(best.width, best.height);
            List<String> focus = settings.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                settings.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(settings);
            int turn = (info.orientation - rotation + 360) % 360;
            camera.setDisplayOrientation(turn);
            camera.setPreviewTexture(surface);
            camera.startPreview();
            camera.setOneShotPreviewCallback(this::look);
            int width = turn % 180 == 0 ? best.width : best.height, height = turn % 180 == 0 ? best.height : best.width;
            runOnUiThread(() -> fill(width, height));
        } catch (IOException | RuntimeException e) {
            stop();
            say("The camera is not available. Is another app using it?");
        }
    }

    /** Covers the screen without stretching the picture. */
    private void fill(int width, int height) {
        float w = view.getWidth(), h = view.getHeight(), scale = Math.max(w / width, h / height);
        Matrix matrix = new Matrix();
        matrix.setScale(width * scale / w, height * scale / h, w / 2, h / 2);
        view.setTransform(matrix);
    }

    private void look(byte[] picture, Camera from) {
        if (camera == null) return;
        Camera.Size size = from.getParameters().getPreviewSize();
        String found = Qr.read(picture, size.width, size.height);
        if (Wifi.Invite.parse(found) != null) {
            runOnUiThread(() -> {
                setResult(RESULT_OK, new Intent().putExtra(LINK, found));
                finish();
            });
            return;
        }
        if (found != null) say("That is not a room code. On the other phone, open Phones and tap Start a room");
        camera.setOneShotPreviewCallback(this::look);
    }

    private void say(String message) {
        runOnUiThread(() -> {
            if (!message.contentEquals(text.getText())) text.setText(message);
        });
    }

    private void stop() {
        if (camera == null) return;
        camera.release();
        camera = null;
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) { start(surface); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) { }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) { return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) { }
}
