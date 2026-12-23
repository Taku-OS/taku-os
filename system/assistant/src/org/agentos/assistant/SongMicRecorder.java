// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Recorder and buffers are confined to one worker. The caller can check deadlines independently. */
final class SongMicRecorder {
    private record Deadline(long at, String stage, String code) {}
    private volatile Deadline deadline = new Deadline(SystemClock.elapsedRealtime() + 3_000,
            "foreground", "SONG_MIC_FOREGROUND_TIMEOUT");
    final AtomicReference<SongFailure> failure = new AtomicReference<>();

    private volatile AudioRecord reading;
    private volatile float capturedFraction;

    float capturedFraction() { return capturedFraction; }

    // Interrupts cannot necessarily wake a native read. Keep release on the owner thread.
    void stopStuckRead() {
        AudioRecord stuck = reading;
        if (stuck != null) new Thread(() -> {
            try { stuck.stop(); } catch (RuntimeException ignored) { }
        }, "song-microphone-stop").start();
    }

    void fail(SongFailure cause) {
        failure.compareAndSet(null, cause);
    }

    long check() throws SongFailure {
        SongFailure cause = failure.get();
        if (cause != null) throw cause;
        long now = SystemClock.elapsedRealtime();
        Deadline limit = deadline;
        if (now >= limit.at) throw new SongFailure(limit.stage, limit.code);
        return now;
    }

    short[] record(Context host, int seconds) throws SongFailure, InterruptedException {
        deadline = new Deadline(check() + 2_500, "initialize", "SONG_MIC_INITIALIZE_TIMEOUT");
        short[] raw = null;
        try {
            AudioManager audio = host.getSystemService(AudioManager.class);
            if (audio.getMode() != AudioManager.MODE_NORMAL) throw new SongFailure("initialize", "SONG_MIC_BUSY");
            for (AudioRecordingConfiguration config : audio.getActiveRecordingConfigurations()) {
                if (config.isClientSilenced()) continue;
                if (config.getClientAudioSource() == MediaRecorder.AudioSource.VOICE_RECOGNITION
                        && AudioSessionBridge.isWakeListener(host, config)) continue;
                throw new SongFailure("initialize", "SONG_MIC_BUSY");
            }
            // Only unsupported formats can fall back. Never start a second recording after a read.
            for (int rate : new int[] {16_000, 48_000, 44_100}) {
                check();
                AudioRecord recorder = open(host, rate);
                if (recorder == null) continue;
                SilenceMonitor monitor = new SilenceMonitor();
                int actual;
                boolean registered = false;
                boolean started = false;
                try {
                    check();
                    if (recorder.getState() != AudioRecord.STATE_INITIALIZED) continue;
                    actual = recorder.getSampleRate();
                    if (actual < 8_000 || actual > 192_000 || recorder.getChannelCount() != 1
                            || recorder.getAudioFormat() != AudioFormat.ENCODING_PCM_16BIT) continue;
                    raw = new short[actual * seconds];
                    recorder.registerAudioRecordingCallback(Runnable::run, monitor);
                    registered = true;
                    check();
                    reading = recorder;
                    recorder.startRecording();
                    started = true;
                    long start = check();
                    if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        throw new SongFailure("initialize", "SONG_MIC_START_FAILED");
                    }
                    deadline = new Deadline(start + 1_500, "capture", "SONG_MIC_FIRST_FRAME_TIMEOUT");
                    monitor.accept(recorder.getActiveRecordingConfiguration());
                    readFully(recorder, raw, start + seconds * 1_000L + 1_500);
                    monitor.accept(recorder.getActiveRecordingConfiguration());
                    deadline = new Deadline(check() + 1_500, "cleanup", "SONG_MIC_RELEASE_TIMEOUT");
                } finally {
                    reading = null;
                    try {
                        if (started) recorder.stop();
                    } finally {
                        try { if (registered) recorder.unregisterAudioRecordingCallback(monitor); }
                        finally { recorder.release(); }
                    }
                }
                check();
                short[] pcm = SongAudioPcm.resample(raw, raw.length, actual);
                long energy = SongAudioPcm.sumSquares(pcm);
                if (SongAudioPcm.tooQuiet(pcm, energy)) {
                    Arrays.fill(pcm, (short) 0);
                    throw new SongFailure("capture", energy == 0 ? "SONG_MIC_SILENT" : "SONG_MIC_TOO_QUIET");
                }
                // Some audio HALs return successful reads padded with digital zeroes.
                // Reject too little signal, without splicing away pauses or extending consent.
                int nonempty = 0;
                for (int i = 0; i < pcm.length; i += 160) { // 10 ms at 16 kHz
                    for (int j = i; j < i + 160; ++j) {
                        if (pcm[j] != 0) { nonempty++; break; }
                    }
                }
                if (nonempty < 400) {
                    Arrays.fill(pcm, (short) 0);
                    throw new SongFailure("capture", "SONG_MIC_INSUFFICIENT_AUDIO");
                }
                return pcm;
            }
            check();
            throw new SongFailure("initialize", "SONG_MIC_UNSUPPORTED");
        } catch (SecurityException denied) {
            throw new SongFailure(deadline.stage, "SONG_MIC_PERMISSION_REQUIRED");
        } catch (RuntimeException failed) {
            throw new SongFailure(deadline.stage, switch (deadline.stage) {
                case "initialize" -> "SONG_MIC_INITIALIZE_FAILED";
                case "cleanup" -> "SONG_MIC_RELEASE_FAILED";
                default -> "SONG_MIC_READ_FAILED";
            });
        } finally {
            if (raw != null) Arrays.fill(raw, (short) 0);
        }
    }

    private AudioRecord open(Context host, int rate) throws SongFailure {
        int minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) return null;
        check();
        try {
            return new AudioRecord.Builder().setContext(host).setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(Math.max(minimum, rate * 2)).build();
        } catch (IllegalArgumentException | UnsupportedOperationException unsupported) {
            return null;
        }
    }

    private void readFully(AudioRecord recorder, short[] raw, long end) throws SongFailure, InterruptedException {
        int filled = 0;
        while (filled < raw.length) {
            check();
            int requested = Math.min(2048, raw.length - filled);
            int count = recorder.read(raw, filled, requested, AudioRecord.READ_NON_BLOCKING);
            long now = check();
            if (count < 0 || count > requested) {
                throw new SongFailure("capture", switch (count) {
                    case AudioRecord.ERROR_DEAD_OBJECT -> "SONG_MIC_DEAD_OBJECT";
                    case AudioRecord.ERROR_BAD_VALUE -> "SONG_MIC_BAD_VALUE";
                    case AudioRecord.ERROR_INVALID_OPERATION -> "SONG_MIC_INVALID_OPERATION";
                    default -> "SONG_MIC_READ_FAILED";
                });
            }
            if (count == 0) {
                Thread.sleep(10);
                continue;
            }
            filled += count;
            capturedFraction = (float) filled / raw.length;
            // Neither intermittent empty reads nor a trickle of tiny reads can extend the total limit.
            deadline = now + 800 < end
                    ? new Deadline(now + 800, "capture", "SONG_MIC_STALLED")
                    : new Deadline(end, "capture", "SONG_MIC_SAMPLE_TIMEOUT");
        }
    }

    private final class SilenceMonitor extends AudioManager.AudioRecordingCallback {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            for (AudioRecordingConfiguration config : configs) accept(config);
        }

        void accept(AudioRecordingConfiguration config) {
            if (config != null && config.isClientSilenced()) {
                fail(new SongFailure("capture", "SONG_MIC_SILENCED"));
            }
        }
    }
}
