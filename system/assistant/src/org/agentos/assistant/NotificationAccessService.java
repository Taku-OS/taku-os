package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/** Public SDK listener; no shadow notification database or historical content cache. */
public final class NotificationAccessService extends NotificationListenerService {
    private static volatile NotificationAccessService connectedService;

    @Override public void onListenerConnected() {
        super.onListenerConnected();
        synchronized (NotificationAccessService.class) { connectedService = this; }
    }
    @Override public void onListenerDisconnected() { disconnect(); super.onListenerDisconnected(); }
    @Override public void onDestroy() { disconnect(); super.onDestroy(); }
    private void disconnect() {
        synchronized (NotificationAccessService.class) { if (connectedService == this) connectedService = null; }
    }
    static boolean granted(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) throw new IllegalStateException("NOTIFICATIONS_PROVIDER_ERROR");
        return manager.isNotificationListenerAccessGranted(new ComponentName(context, NotificationAccessService.class));
    }
    static boolean connected() { return connectedService != null; }
    static void rebind(Context context) {
        if (granted(context) && !connected()) requestRebind(new ComponentName(context, NotificationAccessService.class));
    }
    private static NotificationAccessService require(Context context) {
        if (!granted(context)) throw new IllegalStateException("NOTIFICATION_ACCESS_DISABLED");
        NotificationAccessService service = connectedService;
        if (service == null) {
            rebind(context);
            throw new IllegalStateException("NOTIFICATION_LISTENER_DISCONNECTED");
        }
        return service;
    }
    static StatusBarNotification[] active(Context context) {
        NotificationAccessService service = require(context);
        StatusBarNotification[] active = service.getActiveNotifications();
        if (active == null || connectedService != service) throw new IllegalStateException("NOTIFICATION_LISTENER_DISCONNECTED");
        return active;
    }
    static void dismiss(Context context, String key) { require(context).cancelNotification(key); }
    static void invoke(Context context, Notification.Action action, String reply) {
        require(context);
        if (action.actionIntent == null) throw new IllegalArgumentException("ACTION_NOT_INVOCABLE");
        try {
            if (reply == null) action.actionIntent.send();
            else {
                RemoteInput[] inputs = action.getRemoteInputs();
                if (inputs == null || inputs.length == 0) throw new IllegalArgumentException("ACTION_NOT_REPLYABLE");
                Bundle results = new Bundle();
                for (RemoteInput input : inputs) results.putCharSequence(input.getResultKey(), reply);
                Intent fillIn = new Intent();
                RemoteInput.addResultsToIntent(inputs, fillIn, results);
                action.actionIntent.send(context, 0, fillIn);
            }
        } catch (PendingIntent.CanceledException canceled) { throw new IllegalStateException("ACTION_CANCELED"); }
    }
}
