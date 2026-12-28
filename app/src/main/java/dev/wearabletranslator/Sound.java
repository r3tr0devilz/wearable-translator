package dev.wearabletranslator;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.SystemClock;
import java.io.IOException;
import java.io.InputStream;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** The phone's microphone, loudspeaker and earphones. */
final class Sound {
    /** Keeps the mic closed a little longer, so the end of the loudspeaker's voice is not heard. */
    private static final long ECHO_TAIL_MS = 400;
    private static final Set<Integer> EARPHONES = Set.of(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            26 /* TYPE_BLE_HEADSET, Android 12 */, AudioDeviceInfo.TYPE_HEARING_AID);

    private final AudioManager audio;
    private volatile boolean speakerBusy;
    private volatile long openAgainAt;

    Sound(Context context) {
        audio = context.getSystemService(AudioManager.class);
    }

    static AudioDeviceInfo earphones(AudioManager audio) {
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (EARPHONES.contains(d.getType())) return d;
        }
        return null;
    }

    private AudioDeviceInfo builtIn(int direction, int type) {
        for (AudioDeviceInfo d : audio.getDevices(direction)) if (d.getType() == type) return d;
        return null;
    }

    private boolean micClosed() {
        return speakerBusy || SystemClock.elapsedRealtime() < openAgainAt;
    }

    /** Records until closed. */
    final class Mic extends Thread implements AutoCloseable {
        private static final int CHUNK = Listener.RATE / 1000 * 60 * 2;  // 60 ms
        private final Consumer<byte[]> onAudio;
        private final Consumer<Double> onLevel;
        private final Consumer<String> onError;
        private volatile boolean closed;

        Mic(Consumer<byte[]> onAudio, Consumer<Double> onLevel, Consumer<String> onError) {
            super("microphone");
            this.onAudio = onAudio;
            this.onLevel = onLevel;
            this.onError = onError;
        }

        @Override public void close() {
            closed = true;
        }

        @SuppressLint("MissingPermission")  // asked for before the service starts
        @Override public void run() {
            AudioRecord record = null;
            try {
                int size = Math.max(CHUNK * 8, AudioRecord.getMinBufferSize(Listener.RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
                record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Listener.RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size);
                record.setPreferredDevice(builtIn(AudioManager.GET_DEVICES_INPUTS, AudioDeviceInfo.TYPE_BUILTIN_MIC));
                record.startRecording();
                while (!closed) {
                    byte[] pcm = new byte[CHUNK];
                    int read = record.read(pcm, 0, CHUNK);
                    if (read < 0) throw new IllegalStateException("read " + read);
                    if (closed) break;
                    // Silence instead of a gap: the service keeps its sense of time.
                    if (micClosed()) pcm = new byte[read];
                    else if (read < CHUNK) pcm = java.util.Arrays.copyOf(pcm, read);
                    onAudio.accept(pcm);
                    onLevel.accept(level(pcm));
                }
            } catch (RuntimeException e) {
                if (!closed) onError.accept("The microphone is not available. Is another app using it?");
            } finally {
                if (record != null) record.release();
            }
        }
    }

    /** 0 for silence to 1 for loud speech. */
    static double level(byte[] pcm) {
        double sum = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int sample = (pcm[i] & 0xff) | (pcm[i + 1] << 8);
            sum += (double) sample * sample;
        }
        double decibels = 20 * Math.log10(Math.sqrt(sum / Math.max(1, pcm.length / 2)) / 32768 + 1e-9);
        return Math.max(0, Math.min(1, (decibels + 60) / 45));
    }

    /**
     * Plays 16-bit mono sound while it arrives and returns when it has ended.
     *
     * @param toMe        earphones if there are any, otherwise the loudspeaker
     * @param wrongOutput told when the phone plays it somewhere else than asked
     */
    void play(InputStream pcm, boolean toMe, Runnable started, BooleanSupplier cancelled,
              Consumer<String> wrongOutput) throws IOException {
        AudioDeviceInfo ears = toMe ? earphones(audio) : null;
        AudioDeviceInfo wanted = ears != null ? ears
                : builtIn(AudioManager.GET_DEVICES_OUTPUTS, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        AudioFormat format = new AudioFormat.Builder().setSampleRate(Voice.RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();
        int size = Math.max(Voice.RATE / 2, AudioTrack.getMinBufferSize(Voice.RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT));
        AudioTrack track = new AudioTrack.Builder().setAudioFormat(format).setBufferSizeInBytes(size)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build();
        try {
            track.setPreferredDevice(wanted);
            byte[] buffer = new byte[4800];  // 100 ms
            long frames = 0;
            int kept = 0;
            boolean checked = false;
            for (int read; !cancelled.getAsBoolean() && (read = pcm.read(buffer, kept, buffer.length - kept)) >= 0; ) {
                int ready = (kept + read) & ~1;  // whole samples only
                if (frames == 0) {
                    if (ready == 0) {
                        kept += read;
                        continue;
                    }
                    speakerBusy = ears == null;
                    track.play();
                    started.run();
                }
                for (int at = 0; at < ready; ) {
                    int wrote = track.write(buffer, at, ready - at);
                    if (wrote <= 0) throw new IOException("The phone could not play the translation");
                    at += wrote;
                }
                frames += ready / 2;
                kept = kept + read - ready;
                if (kept == 1) buffer[0] = buffer[ready];
                AudioDeviceInfo actual = checked ? null : track.getRoutedDevice();
                if (actual != null && wanted != null) {
                    checked = true;
                    if (actual.getId() != wanted.getId()) {
                        if (actual.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) speakerBusy = true;
                        wrongOutput.accept(ears == null
                                ? "This phone does not use its loudspeaker while earphones are connected"
                                : "This phone did not use the earphones");
                    }
                }
            }
            if (frames == 0 && !cancelled.getAsBoolean()) throw new IOException("Soniox returned no sound");
            finish(track, frames, cancelled);
        } finally {
            track.release();
            if (speakerBusy) openAgainAt = SystemClock.elapsedRealtime() + (cancelled.getAsBoolean() ? 100 : ECHO_TAIL_MS);
            speakerBusy = false;
        }
    }

    private static void finish(AudioTrack track, long frames, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            track.pause();
            return;
        }
        long left = Math.max(0, frames - (track.getPlaybackHeadPosition() & 0xffffffffL));
        track.stop();  // plays what is left first
        long end = SystemClock.elapsedRealtime() + left * 1000 / Voice.RATE + 200;
        while (SystemClock.elapsedRealtime() < end && !cancelled.getAsBoolean()) SystemClock.sleep(20);
        if (cancelled.getAsBoolean()) {
            track.setVolume(0);
        }
    }

    /** True while the loudspeaker talks, when the microphone hears nothing else. */
    boolean speakerBusy() {
        return speakerBusy;
    }

    boolean hasEarphones() {
        return earphones(audio) != null;
    }
}
