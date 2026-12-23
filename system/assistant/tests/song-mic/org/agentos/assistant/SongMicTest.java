// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class SongMicTest {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static final class Host extends Context {
        final SongMicCaptureService service = new SongMicCaptureService();
        boolean deny, delay, reject, cancelBeforeStart;
        int starts;
        Intent pending;
        @Override public int checkSelfPermission(String permission) { return deny ? -1 : 0; }
        @Override public ComponentName startForegroundService(Intent intent) {
            starts++;
            if (reject) throw new SecurityException("private framework details");
            pending = intent;
            if (delay) {
                SystemClock.now += 3_001;
            } else {
                if (cancelBeforeStart) service.onStartCommand(new Intent(this, SongMicCaptureService.class)
                        .setAction("cancel." + intent.getAction()), 0, starts);
                service.onStartCommand(intent, 0, starts);
            }
            return new ComponentName();
        }
        @Override public boolean stopService(Intent intent) {
            throw new AssertionError("queued foreground start must be promoted before shutting down");
        }
    }

    private static Host host;
    private static void reset() {
        host = new Host();
        AudioRecord.reset();
        AudioSessionBridge.busy = AudioSessionBridge.wake = false;
        AudioManager.mode = 0;
        AudioManager.active = List.of();
        Service.reject = Looper.main = false;
        Service.starts = 0;
        Notification.smallIcon = 0;
        Notification.color = 0;
        SystemClock.now = 0;
    }

    private static void clean() {
        check(!Service.running && !SongMicCaptureService.isActive(), "FGS stopped");
        check(SongMicCaptureService.capturedFraction() == 0f, "no stale capture progress");
        for (AudioRecord r : AudioRecord.opened) check(r.released, "candidate released");
        short[] raw = AudioRecord.raw;
        check(raw == null || Arrays.equals(raw, new short[raw.length]), "capture buffer wiped");
    }

    private static void fails(int seconds, String stage, String code) throws Exception {
        try {
            SongMicCaptureService.capture(host, seconds);
            throw new AssertionError("accepted " + code);
        } catch (SongFailure failure) {
            check(stage.equals(failure.stage) && code.equals(failure.code),
                    "expected " + stage + "/" + code + ", got " + failure.stage + "/" + failure.code);
        }
        clean();
    }

    private static void success(int seconds) throws Exception {
        short[] pcm = SongMicCaptureService.capture(host, seconds);
        try {
            check(pcm != AudioRecord.raw && pcm.length == seconds * 16_000, "exact 16 kHz mono output");
            check(pcm[0] == 512 && pcm[pcm.length - 1] == -512, "all frames present");
            check(Service.starts == 1, "one microphone FGS");
            check(Notification.smallIcon == R.drawable.taku_ic_mic, "Taku mic notification icon");
            check(Notification.color == R.color.taku_brand, "Taku brand notification color");
            clean();
        } finally { Arrays.fill(pcm, (short) 0); }
    }

    private static void firstFrameAndProgress() throws Exception {
        reset();
        AudioRecord.empty = 1;
        AudioRecord.limit = 800;
        AudioRecord.stepMs = 100;
        List<Float> progress = new ArrayList<>();
        AudioRecord.onRead = new Runnable() {
            @Override public void run() {
                progress.add(SongMicCaptureService.capturedFraction());
                AudioRecord.onRead = this;
            }
        };
        fails(5, "capture", "SONG_MIC_STALLED");
        check(progress.get(1) == 0f && progress.get(2) == 0.01f, "only 800 of 80,000 frames counted after empty read");
        for (int rate : new int[]{16_000, 48_000, 44_100}) {
            reset();
            AudioRecord.supported = rate;
            AudioRecord.empty = 2;
            AudioRecord.stepMs = 30;
            success(rate == 16_000 ? 5 : 8);
            check(AudioRecord.raw.length == (rate == 16_000 ? 5 : 8) * rate, "rate fallback");
        }
        reset(); AudioRecord.actual = 48_000; success(5);
        check(AudioRecord.raw.length == 240_000, "use actual device rate");
        reset(); AudioRecord.supported = 0; fails(5, "initialize", "SONG_MIC_UNSUPPORTED");
        check(AudioRecord.opened.size() == 3, "bounded fallback");
        reset(); AudioRecord.initMs = 2_501; fails(5, "initialize", "SONG_MIC_INITIALIZE_TIMEOUT");
        check(AudioRecord.reads == 0, "late initialization cannot record");
        reset(); AudioRecord.failStart = true; fails(5, "initialize", "SONG_MIC_START_FAILED");
        reset(); AudioRecord.limit = 0; AudioRecord.stepMs = 400;
        fails(5, "capture", "SONG_MIC_FIRST_FRAME_TIMEOUT");
        for (int frames : new int[]{1, 32_000, 79_999}) {
            reset(); AudioRecord.limit = frames; AudioRecord.stepMs = 100;
            fails(5, "capture", "SONG_MIC_STALLED");
            check(AudioRecord.opened.size() == 1, "partial input never retried");
        }
        reset(); AudioRecord.stepMs = 200; fails(5, "capture", "SONG_MIC_SAMPLE_TIMEOUT");
        reset(); success(10);
        reset(); AudioRecord.stepMs = 125; success(5);
        check(SystemClock.now == 5_000, "full five seconds not cut off at startup budget");
    }

    private static void badInputs() throws Exception {
        reset(); AudioRecord.muted = true; fails(5, "capture", "SONG_MIC_SILENCED");
        check(AudioRecord.reads == 0, "initial mute checked");
        reset(); AudioRecord.callbackMute = true; fails(5, "capture", "SONG_MIC_SILENCED");
        reset(); AudioRecord.sample = 0; fails(5, "capture", "SONG_MIC_SILENT");
        reset(); AudioRecord.constant = true; fails(5, "capture", "SONG_MIC_TOO_QUIET");
        reset(); AudioRecord.paddedAfter = 63_840; fails(5, "capture", "SONG_MIC_INSUFFICIENT_AUDIO");
        reset(); AudioRecord.sample = -7; fails(5, "capture", "SONG_MIC_TOO_QUIET");
        reset(); AudioRecord.failRead = true; fails(5, "capture", "SONG_MIC_READ_FAILED");
        reset(); AudioRecord.failRelease = true; fails(5, "cleanup", "SONG_MIC_RELEASE_FAILED");
        for (int error : new int[]{-1, -2, -3, -6, 4096}) {
            reset(); AudioRecord.error = error;
            fails(5, "capture", switch (error) {
                case -2 -> "SONG_MIC_BAD_VALUE";
                case -3 -> "SONG_MIC_INVALID_OPERATION";
                case -6 -> "SONG_MIC_DEAD_OBJECT";
                default -> "SONG_MIC_READ_FAILED";
            });
            check(AudioRecord.opened.size() == 1, "no retry on read error");
        }
        reset(); AudioManager.mode = 2; fails(5, "initialize", "SONG_MIC_BUSY");
        reset(); AudioManager.active = List.of(new AudioRecordingConfiguration(1, false));
        fails(5, "initialize", "SONG_MIC_BUSY");
        check(AudioRecord.opened.isEmpty(), "do not displace active meeting");
        reset(); AudioSessionBridge.busy = true; fails(5, "foreground", "SONG_MIC_BUSY");
        check(host.starts == 0, "do not displace starting meeting");
        reset(); AudioManager.active = List.of(new AudioRecordingConfiguration(6, false));
        fails(5, "initialize", "SONG_MIC_BUSY");
        reset(); AudioManager.active = List.of(new AudioRecordingConfiguration(6, false));
        AudioSessionBridge.wake = true; success(5);
    }

    private static void lifecycle() throws Exception {
        reset(); fails(4, "validate", "SONG_INVALID_DURATION"); fails(11, "validate", "SONG_INVALID_DURATION");
        Looper.main = true; fails(5, "foreground", "SONG_MIC_WORKER_REQUIRED");
        reset(); host.deny = true; fails(5, "foreground", "SONG_MIC_PERMISSION_REQUIRED");
        check(host.starts == 0 && AudioRecord.opened.isEmpty(), "permission before FGS");
        reset(); host.reject = true; fails(5, "foreground", "SONG_MIC_START_FAILED");
        reset(); Service.reject = true; fails(5, "foreground", "SONG_MIC_START_FAILED");
        reset(); host.cancelBeforeStart = true; fails(5, "capture", "SONG_CANCELLED");
        check(Service.starts == 1 && AudioRecord.opened.isEmpty(), "already cancelled request promoted without recording");
        reset(); host.delay = true; fails(5, "foreground", "SONG_MIC_FOREGROUND_TIMEOUT");
        check(Service.starts == 0 && AudioRecord.opened.isEmpty(), "request timed out before start was delivered");
        Intent staleStart = host.pending;
        host.service.onStartCommand(staleStart, 0, 1);
        check(Service.starts == 1, "late FGS start still promoted");
        check(!Service.running && AudioRecord.opened.isEmpty(), "late promotion stopped without recording");
        reset(); AudioRecord.onRead = () -> host.service.onDestroy();
        fails(5, "capture", "SONG_MIC_SERVICE_STOPPED");
        reset(); AudioRecord.onRead = () -> host.service.onStartCommand(PendingIntent.cancel, 0, 2);
        fails(5, "capture", "SONG_CANCELLED");
        Intent staleCancel = PendingIntent.cancel;
        reset(); AudioRecord.onRead = () -> {
            host.service.onStartCommand(staleStart, 0, 2);
            host.service.onStartCommand(staleCancel, 0, 3);
            try { SongMicCaptureService.capture(host, 5); throw new AssertionError("concurrent capture"); }
            catch (SongFailure failure) { check(failure.code.equals("SONG_MIC_BUSY"), "busy"); }
        };
        success(5);
        reset(); Thread caller = Thread.currentThread();
        AudioRecord.onRead = caller::interrupt;
        fails(5, "capture", "SONG_CANCELLED");
        check(Thread.interrupted(), "caller interrupt preserved");
        reset(); AudioRecord.onRead = () -> {
            SystemClock.now += 1_501;
            try {
                if (!new CountDownLatch(1).await(1, TimeUnit.SECONDS)) throw new AssertionError("watchdog missed read");
            } catch (InterruptedException expected) { }
        };
        fails(5, "capture", "SONG_MIC_FIRST_FRAME_TIMEOUT");
        reset(); AudioRecord.onRead = () -> {
            AudioRecord recorder = AudioRecord.opened.get(0);
            SystemClock.now += 1_501;
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (recorder.started && System.nanoTime() < end) {
                try { Thread.sleep(10); } catch (InterruptedException ignored) { }
            }
            check(!recorder.started, "stuck native read required an independent stop");
        };
        fails(5, "capture", "SONG_MIC_FIRST_FRAME_TIMEOUT");
        reset(); success(5);
    }

    public static void main(String[] args) throws Exception {
        firstFrameAndProgress();
        badInputs();
        lifecycle();
        System.out.println("SongMicTest PASS checks=" + checks);
    }
}
