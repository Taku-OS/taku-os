package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** The sensor is opened only after this brief, visible camera foreground host is ready. */
public final class CameraCaptureService extends Service {
    private static CompletableFuture<CameraCaptureService> ready;
    private static long generation;
    private CompletableFuture<CameraCaptureService> startup;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        synchronized (CameraCaptureService.class) {
            // A late start from an expired capture must not satisfy a newer acquire.
            if (ready == null) { stopSelf(); return START_NOT_STICKY; }
            if (intent == null || intent.getLongExtra("generation", -1) != generation) return START_NOT_STICKY;
            startup = ready;
            try {
                NotificationManager manager = getSystemService(NotificationManager.class);
                manager.createNotificationChannel(new NotificationChannel("camera-capture", "Camera capture", NotificationManager.IMPORTANCE_LOW));
                Notification notification = new Notification.Builder(this, "camera-capture")
                        .setSmallIcon(R.drawable.taku_ic_camera).setColor(getColor(R.color.taku_brand))
                        .setContentTitle("Taku is taking a photo").setContentText("The camera is active.")
                        .setOngoing(true).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build();
                startForeground(110, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
                startup.complete(this);
            } catch (Exception failure) {
                startup.completeExceptionally(failure);
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }
    @Override public void onDestroy() {
        synchronized (CameraCaptureService.class) {
            if (startup != null && ready == startup) {
                ready = null;
                startup.completeExceptionally(new IllegalStateException("CAMERA_SERVICE_UNAVAILABLE"));
            }
        }
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    public static CameraCaptureService acquire(Context context) throws Exception {
        CompletableFuture<CameraCaptureService> pending;
        synchronized (CameraCaptureService.class) {
            ready = new CompletableFuture<>();
            pending = ready;
            context.startForegroundService(new Intent(context, CameraCaptureService.class).putExtra("generation", ++generation));
        }
        return pending.get(3, TimeUnit.SECONDS);
    }
    public static void release(Context context) {
        synchronized (CameraCaptureService.class) {
            if (ready != null) {
                CameraCaptureService host = ready.isCompletedExceptionally() ? null : ready.getNow(null);
                if (host != null) host.stopForeground(STOP_FOREGROUND_REMOVE);
            }
            ready = null;
            context.stopService(new Intent(context, CameraCaptureService.class));
        }
    }
}
