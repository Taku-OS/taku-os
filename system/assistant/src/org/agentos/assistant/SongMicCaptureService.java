// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.Looper;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/** One confirmed sample, with no dependency on meeting recording or its storage. */
public final class SongMicCaptureService extends Service {
    private static final String CHANNEL = "song-identification";
    private static final AtomicReference<Request> ACTIVE = new AtomicReference<>();

    static boolean isActive() { return ACTIVE.get() != null; }

    /** Progress follows captured frames, excluding service startup and empty reads. */
    static float capturedFraction() {
        Request request = ACTIVE.get();
        return request == null ? 0f : request.mic.capturedFraction();
    }

    /** Invoke off the main thread while the confirming Activity is visible. The caller wipes the result. */
    static short[] capture(Context context, int seconds) throws SongFailure {
        if (seconds < 5 || seconds > 10) throw new SongFailure("validate", "SONG_INVALID_DURATION");
        if (Looper.getMainLooper().isCurrentThread()) {
            throw new SongFailure("foreground", "SONG_MIC_WORKER_REQUIRED");
        }
        if (Thread.currentThread().isInterrupted()) throw cancelled();
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new SongFailure("foreground", "SONG_MIC_PERMISSION_REQUIRED");
        }
        Request request = new Request(seconds);
        if (!ACTIVE.compareAndSet(null, request)) throw new SongFailure("foreground", "SONG_MIC_BUSY");
        return request.capture(context);
    }

    private static SongFailure cancelled() {
        return new SongFailure("capture", "SONG_CANCELLED");
    }

    private static final class Request {
        final String id = UUID.randomUUID().toString();
        final CompletableFuture<SongMicCaptureService> ready = new CompletableFuture<>();
        final SongMicRecorder mic = new SongMicRecorder();
        final int seconds;
        volatile SongMicCaptureService host;
        volatile short[] sample;

        Request(int seconds) { this.seconds = seconds; }

        short[] capture(Context context) throws SongFailure {
            // The caller also watches the deadline while the audio thread is inside a platform call.
            Thread worker = new Thread(() -> run(context), "song-microphone");
            try {
                worker.start();
            } catch (RuntimeException failed) {
                ACTIVE.compareAndSet(this, null);
                throw new SongFailure("foreground", "SONG_MIC_START_FAILED");
            }
            try {
                while (worker.isAlive()) {
                    mic.check();
                    worker.join(40);
                }
                mic.check();
                if (Thread.currentThread().isInterrupted()) throw cancelled();
                if (sample == null) throw new SongFailure("capture", "SONG_MIC_FAILED");
                return sample;
            } catch (InterruptedException interrupted) {
                mic.fail(cancelled());
                Thread.currentThread().interrupt();
            } catch (SongFailure failure) {
                mic.fail(failure);
            }
            worker.interrupt();
            boolean interrupted = Thread.interrupted();
            try {
                worker.join(150);
                if (worker.isAlive()) {
                    mic.stopStuckRead();
                    worker.join(150);
                }
            } catch (InterruptedException again) {
                interrupted = true;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            // The worker retains ownership of ACTIVE and all resources until teardown completes.
            // Either side may win the handoff race. Both discard an abandoned sample.
            if (sample != null) Arrays.fill(sample, (short) 0);
            throw mic.failure.get();
        }

        private void run(Context context) {
            try {
                mic.check();
                if (AudioSessionBridge.get(context).microphoneBusy()) {
                    throw new SongFailure("foreground", "SONG_MIC_BUSY");
                }
                mic.check();
                Intent start = new Intent(context, SongMicCaptureService.class).setAction(id);
                if (context.startForegroundService(start) == null)
                    throw new SongFailure("foreground", "SONG_MIC_START_FAILED");
                SongMicCaptureService service = ready.get();
                mic.check();
                sample = mic.record(service, seconds);
            } catch (SongFailure failure) {
                mic.fail(failure);
            } catch (InterruptedException interrupted) {
                mic.fail(cancelled());
            } catch (ExecutionException | RuntimeException failed) {
                mic.fail(new SongFailure("foreground", "SONG_MIC_START_FAILED"));
            } finally {
                synchronized (this) {
                    try {
                        if (host != null) {
                            try { host.stopForeground(STOP_FOREGROUND_REMOVE); }
                            finally { host.stopSelf(); }
                        }
                        // A queued start still owes the framework a foreground transition.
                    } catch (RuntimeException failed) {
                        mic.fail(new SongFailure("cleanup", "SONG_MIC_RELEASE_FAILED"));
                    } finally {
                        host = null;
                        if (mic.failure.get() != null && sample != null) Arrays.fill(sample, (short) 0);
                        ACTIVE.compareAndSet(this, null);
                    }
                }
            }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Request request = ACTIVE.get();
        String action = intent == null ? null : intent.getAction();
        if (action != null && action.startsWith("cancel.")) {
            if (request == null) stopSelf(startId);
            else if (("cancel." + request.id).equals(action)) request.mic.fail(cancelled());
        } else if (request == null) {
            promote(null, startId);
        } else {
            synchronized (request) {
                // A stale start delivered to an active recorder cannot take over its notification.
                if (request.host != this) {
                    boolean current = ACTIVE.get() == request && request.id.equals(action)
                            && !request.ready.isDone() && request.mic.failure.get() == null;
                    promote(current ? request : null, startId);
                }
            }
        }
        return START_NOT_STICKY;
    }

    private void promote(Request request, int startId) {
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(
                    CHANNEL, getString(R.string.song_title), NotificationManager.IMPORTANCE_LOW));
            Notification.Builder notification = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.taku_ic_mic)
                    .setColor(getColor(R.color.taku_brand))
                    .setContentTitle(getString(R.string.song_title))
                    .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            if (request != null) {
                PendingIntent cancel = PendingIntent.getService(this, 0,
                        new Intent(this, SongMicCaptureService.class).setAction("cancel." + request.id),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
                notification.setContentText(getString(R.string.song_listening, request.seconds)).setOngoing(true)
                        .addAction(new Notification.Action.Builder(null, getString(android.R.string.cancel), cancel).build());
            }
            startForeground(108, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            if (request != null && request.mic.failure.get() == null) {
                request.host = this;
                request.ready.complete(this);
                return;
            }
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (RuntimeException failed) {
            if (request != null) request.ready.completeExceptionally(failed);
        }
        stopSelf(startId);
    }

    @Override public void onDestroy() {
        Request request = ACTIVE.get();
        if (request != null && request.host == this) {
            request.mic.fail(new SongFailure("capture", "SONG_MIC_SERVICE_STOPPED"));
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
