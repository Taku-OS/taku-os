package android.media;

import android.app.Service;
import android.content.Context;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import org.agentos.assistant.SongMicCaptureService;

public class AudioRecord {
    public static final List<AudioRecord> opened = new ArrayList<>();
    public static int paddedAfter;
    public static boolean constant;
    public static int supported, actual, sample, limit, reads, stepMs, initMs, empty, error;
    public static boolean muted, callbackMute, failRead, failRelease, failStart;
    public static Runnable onRead;
    public static short[] raw;
    public static void reset() {
        opened.clear();
        supported = 16000;
        sample = 512;
        constant = false;
        paddedAfter = Integer.MAX_VALUE;
        limit = Integer.MAX_VALUE;
        actual = reads = stepMs = initMs = empty = error = 0;
        muted = callbackMute = failRead = failRelease = failStart = false;
        onRead = null;
        raw = null;
    }

    private AudioManager.AudioRecordingCallback listener;
    public final int rate;
    public volatile boolean started;
    public boolean released;
    private AudioRecord(int rate) { this.rate = rate; opened.add(this); }
    public static int getMinBufferSize(int rate, int channels, int format) { return 512; }
    public int getSampleRate() { return actual > 0 ? actual : rate; }
    public int getState() { return rate == supported ? 1 : 0; }
    public int getChannelCount() { return 1; }
    public int getAudioFormat() { return 2; }
    public int getRecordingState() { return failStart ? 1 : 3; }
    public void registerAudioRecordingCallback(Executor executor, AudioManager.AudioRecordingCallback callback) {
        listener = callback;
    }
    public void unregisterAudioRecordingCallback(AudioManager.AudioRecordingCallback callback) {
        if (callback != listener) throw new AssertionError("wrong callback");
        listener = null;
    }
    public void startRecording() {
        if (!Service.running || listener == null) throw new AssertionError("start before FGS or callback");
        started = true;
    }
    public AudioRecordingConfiguration getActiveRecordingConfiguration() {
        return new AudioRecordingConfiguration(1, muted);
    }
    public int read(short[] pcm, int offset, int size, int mode) {
        if (!started || !Service.running || mode != 1) throw new AssertionError("blocking or unowned read");
        raw = pcm;
        reads++;
        android.os.SystemClock.now += stepMs;
        if (onRead != null) { Runnable action = onRead; onRead = null; action.run(); }
        if (callbackMute) listener.onRecordingConfigChanged(List.of(new AudioRecordingConfiguration(1, true)));
        if (failRead) throw new IllegalStateException("private framework details");
        if (error != 0) { Arrays.fill(pcm, (short) 123); return error; }
        if (reads <= empty || offset >= limit) return 0;
        int count = Math.min(size, limit - offset);
        for (int i = offset; i < offset + count; i++) {
            pcm[i] = (short) (i >= paddedAfter ? 0 : constant || i < pcm.length / 2 ? sample : -sample);
        }
        return count;
    }
    public void stop() { started = false; }
    public void release() {
        if (started || listener != null || released) throw new AssertionError("bad release");
        released = true;
        if (failRelease) throw new IllegalStateException("private framework details");
    }
    public static class Builder {
        private int rate;
        public Builder setContext(Context host) {
            if (!(host instanceof SongMicCaptureService)) throw new AssertionError("wrong attribution");
            return this;
        }
        public Builder setAudioSource(int source) {
            if (source != 1) throw new AssertionError("not MIC");
            return this;
        }
        public Builder setAudioFormat(AudioFormat value) { rate = value.rate; return this; }
        public Builder setBufferSizeInBytes(int size) { return this; }
        public AudioRecord build() {
            android.os.SystemClock.now += initMs;
            return new AudioRecord(rate);
        }
    }
}
