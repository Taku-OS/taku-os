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

/** The microphone is acquired only after this visible foreground host is ready. */
public final class VoiceRecorderService extends Service {
    private static CompletableFuture<VoiceRecorderService> ready;
    private static String readyId;
    private String sessionId;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String id = intent == null ? null : intent.getIdentifier();
        if (id != null && "stop".equals(intent.getAction())) {
            RecorderSessions.finish(getApplicationContext(), id, null);
            synchronized (VoiceRecorderService.class) { if (ready == null) stopSelf(startId); }
            return START_NOT_STICKY;
        }
        synchronized (VoiceRecorderService.class) {
            if (ready == null) { stopSelf(startId); return START_NOT_STICKY; }
            if (!readyId.equals(id)) return START_NOT_STICKY;
        }
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel("voice-recorder", "Voice recording", NotificationManager.IMPORTANCE_LOW));
            PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, VoiceRecorderService.class).setAction("stop").setIdentifier(id),
                    PendingIntent.FLAG_IMMUTABLE);
            Notification notification = new Notification.Builder(this, "voice-recorder")
                    .setSmallIcon(R.drawable.taku_ic_mic).setColor(getColor(R.color.taku_brand))
                    .setContentTitle("Taku is recording a voice memo")
                    .setContentText("Microphone is active. Tap Stop to finish and save.")
                    .setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
            synchronized (VoiceRecorderService.class) {
                // A timed-out acquire must not leave an orphan foreground notification.
                if (!id.equals(readyId)) return START_NOT_STICKY;
                startForeground(109, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                sessionId = id;
                ready.complete(this);
            }
        } catch (Exception failure) {
            synchronized (VoiceRecorderService.class) {
                if (id.equals(readyId)) ready.completeExceptionally(failure);
            }
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        if (sessionId != null) RecorderSessions.finish(getApplicationContext(), sessionId, null);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    public static VoiceRecorderService acquire(Context context, String id) throws Exception {
        CompletableFuture<VoiceRecorderService> pending;
        synchronized (VoiceRecorderService.class) {
            readyId = id;
            ready = new CompletableFuture<>();
            pending = ready;
        }
        context.startForegroundService(new Intent(context, VoiceRecorderService.class).setIdentifier(id));
        return pending.get(10, TimeUnit.SECONDS);
    }
    public static void release(Context context, String id) {
        synchronized (VoiceRecorderService.class) {
            if (!id.equals(readyId)) return;
            ready = null;
            readyId = null;
        }
        context.stopService(new Intent(context, VoiceRecorderService.class));
    }

    static void warnSilenced(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("voice-recorder-warnings", "Voice recording alerts",
                NotificationManager.IMPORTANCE_HIGH));
        manager.notify("voice-recorder", 1, new Notification.Builder(context, "voice-recorder-warnings")
                .setSmallIcon(R.drawable.taku_ic_mic)
                .setContentTitle("Recording interrupted")
                .setContentText("The microphone was silenced. Check Recorder for partial audio.")
                .setAutoCancel(true).build());
    }
}
