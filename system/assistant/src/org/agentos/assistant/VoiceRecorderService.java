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
    private CompletableFuture<VoiceRecorderService> startup;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            RecorderStore.stopFromNotification(this);
            return START_NOT_STICKY;
        }
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel("voice-recorder", "Voice recording", NotificationManager.IMPORTANCE_LOW));
            PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, VoiceRecorderService.class).setAction("stop"),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification notification = new Notification.Builder(this, "voice-recorder")
                    .setSmallIcon(R.drawable.taku_ic_mic).setColor(getColor(R.color.taku_brand))
                    .setContentTitle("Taku is recording a voice memo")
                    .setContentText("Microphone is active. Tap Stop to finish and save.")
                    .setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
            synchronized (VoiceRecorderService.class) {
                // A timed-out acquire must not leave an orphan foreground notification.
                if (ready == null) { stopSelf(); return START_NOT_STICKY; }
                startForeground(109, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                startup = ready;
                startup.complete(this);
            }
        } catch (Exception failure) {
            synchronized (VoiceRecorderService.class) {
                if (ready != null) ready.completeExceptionally(failure);
            }
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        synchronized (VoiceRecorderService.class) { if (ready == startup) ready = null; }
        RecorderStore.hostDestroyed(this);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    public static VoiceRecorderService acquire(Context context) throws Exception {
        CompletableFuture<VoiceRecorderService> pending;
        synchronized (VoiceRecorderService.class) {
            if (ready == null) ready = new CompletableFuture<>();
            pending = ready;
            context.startForegroundService(new Intent(context, VoiceRecorderService.class));
        }
        return pending.get(10, TimeUnit.SECONDS);
    }
    public static void release(Context context) {
        synchronized (VoiceRecorderService.class) { ready = null; }
        context.stopService(new Intent(context, VoiceRecorderService.class));
    }
}
