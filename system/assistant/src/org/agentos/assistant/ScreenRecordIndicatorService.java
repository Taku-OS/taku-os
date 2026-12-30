package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Visible, system-exempted host. No MediaProjection or microphone is acquired. */
public final class ScreenRecordIndicatorService extends Service {
    private static CompletableFuture<ScreenRecordIndicatorService> ready;
    private static String requestedSession;
    private String sessionId;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String id = intent == null ? null : intent.getStringExtra("sessionId");
        if (intent != null && "stop".equals(intent.getAction())) {
            if (id != null && id.equals(sessionId)) QuickActionsStore.stopFromIndicator(this, id);
            else if (sessionId == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            synchronized (ScreenRecordIndicatorService.class) {
                if (ready == null || id == null || !id.equals(requestedSession)) { stopSelf(startId); return START_NOT_STICKY; }
                NotificationManager manager = getSystemService(NotificationManager.class);
                manager.createNotificationChannel(new NotificationChannel("screen-recording", "Screen recording", NotificationManager.IMPORTANCE_LOW));
                if (!manager.areNotificationsEnabled() || manager.getNotificationChannel("screen-recording").getImportance() == NotificationManager.IMPORTANCE_NONE)
                    throw new IllegalStateException("SCREEN_RECORD_SERVICE_UNAVAILABLE");
                PendingIntent stop = PendingIntent.getService(this, 2,
                        new Intent(this, ScreenRecordIndicatorService.class).setAction("stop").setIdentifier(id).putExtra("sessionId", id),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                Notification notification = new Notification.Builder(this, "screen-recording")
                        .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                        .setSmallIcon(R.drawable.taku_ic_camera).setColor(getColor(R.color.taku_brand))
                        .setContentTitle("Taku screen recording is active")
                        .setContentText("Silent video. Tap Stop to finish and save.")
                        .setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
                startForeground(110, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
                sessionId = id; ready.complete(this);
            }
        } catch (Exception failure) {
            synchronized (ScreenRecordIndicatorService.class) { if (ready != null) ready.completeExceptionally(failure); }
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }
    @Override public void onDestroy() {
        boolean unexpected;
        synchronized (ScreenRecordIndicatorService.class) {
            unexpected = sessionId != null && sessionId.equals(requestedSession);
            if (unexpected) { ready = null; requestedSession = null; }
        }
        if (unexpected) QuickActionsStore.stopFromIndicator(getApplicationContext(), sessionId);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    static void acquire(Context context, String sessionId) throws Exception {
        CompletableFuture<ScreenRecordIndicatorService> pending;
        synchronized (ScreenRecordIndicatorService.class) {
            if (ready != null) throw new IllegalStateException("SCREEN_RECORDING_ALREADY_ACTIVE");
            ready = pending = new CompletableFuture<>(); requestedSession = sessionId;
            context.startForegroundService(new Intent(context, ScreenRecordIndicatorService.class).putExtra("sessionId", sessionId));
        }
        pending.get(10, TimeUnit.SECONDS);
    }
    static void expire(Runnable cleanup, int seconds) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(cleanup, (seconds + 60L) * 1000);
    }
    static void release(Context context, String sessionId) {
        synchronized (ScreenRecordIndicatorService.class) {
            if (!sessionId.equals(requestedSession)) return;
            ready = null; requestedSession = null;
            context.stopService(new Intent(context, ScreenRecordIndicatorService.class));
        }
    }
}
