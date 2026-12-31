package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** The sensor is opened only after this brief, visible camera foreground host is ready. */
public final class CameraCaptureService extends Service {
    private static Session active;
    private static long generation;
    private Session startup;

    // Keep service loss tied to this capture only. An already-completed startup future cannot
    // wake a later Camera2 wait, so interrupt its worker as well.
    static final class Session {
        final CompletableFuture<CameraCaptureService> ready = new CompletableFuture<>();
        private Thread owner = Thread.currentThread();
        private boolean destroyed;

        synchronized void destroyed() {
            if (owner == null) return;
            destroyed = true;
            ready.completeExceptionally(new IOException("CAMERA_SERVICE_UNAVAILABLE"));
            owner.interrupt();
        }

        synchronized void release() throws IOException {
            owner = null;
            if (destroyed) throw new IOException("CAMERA_SERVICE_UNAVAILABLE");
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        synchronized (CameraCaptureService.class) {
            // A late start from an expired capture must not satisfy a newer acquire.
            if (active == null) { stopSelf(); return START_NOT_STICKY; }
            if (intent == null || intent.getLongExtra("generation", -1) != generation) return START_NOT_STICKY;
            startup = active;
            try {
                NotificationManager manager = getSystemService(NotificationManager.class);
                manager.createNotificationChannel(new NotificationChannel("camera-capture", "Camera capture", NotificationManager.IMPORTANCE_LOW));
                Notification notification = new Notification.Builder(this, "camera-capture")
                        .setSmallIcon(R.drawable.taku_ic_camera).setColor(getColor(R.color.taku_brand))
                        .setContentTitle(intent.getBooleanExtra("video", false) ? "Taku is recording a video" : "Taku is taking a photo")
                        .setContentText(intent.getBooleanExtra("withAudio", false) ? "Camera and microphone are active." : "The camera is active.")
                        .setOngoing(true).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build();
                startForeground(110, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                        | (intent.getBooleanExtra("withAudio", false) ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
                startup.ready.complete(this);
            } catch (Exception failure) {
                startup.ready.completeExceptionally(failure);
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }
    @Override public void onDestroy() {
        synchronized (CameraCaptureService.class) {
            if (startup != null && active == startup) startup.destroyed();
        }
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    static void acquire(Context context) throws Exception {
        acquire(context, false, false);
    }
    static void acquire(Context context, boolean withAudio, boolean video) throws Exception {
        Session session = new Session();
        long token;
        synchronized (CameraCaptureService.class) {
            active = session;
            token = ++generation;
        }
        context.startForegroundService(new Intent(context, CameraCaptureService.class).putExtra("generation", token)
                .putExtra("withAudio", withAudio).putExtra("video", video));
        session.ready.get(3, TimeUnit.SECONDS);
    }

    static void release(Context context) throws IOException {
        Session session;
        synchronized (CameraCaptureService.class) {
            session = active;
            active = null;
        }
        if (session == null) return;
        try {
            CameraCaptureService host = session.ready.isCompletedExceptionally() ? null : session.ready.getNow(null);
            if (host != null) host.stopForeground(STOP_FOREGROUND_REMOVE);
            context.stopService(new Intent(context, CameraCaptureService.class));
        } finally { session.release(); }
    }
}
