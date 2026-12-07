// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The visible side of hardware use: a camera foreground service while the hub has the camera open, with
 * a Dynamic Island capsule (`taku.island.v2`) whose Stop button is the emergency stop; and, while an
 * emergency stop is latched, a notification whose Clear button opens the confirm screen.
 */
public final class HardwareService extends Service {
    static final String CHANNEL = "hardware";
    static final int IN_USE = 1;
    static final int ESTOP = 2;
    static final String EXTRA_READERS = "readers";
    static final String EXTRA_CONSUMERS = "consumers";

    static void update(Context context, int readers, int consumers, boolean estop, boolean cameraOpen) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        channel(context);
        if (estop) manager.notify(ESTOP, estopNotification(context));
        else manager.cancel(ESTOP);
        Intent service = new Intent(context, HardwareService.class).putExtra(EXTRA_READERS, readers).putExtra(EXTRA_CONSUMERS, consumers);
        try {
            if (cameraOpen) context.startForegroundService(service);
            else context.stopService(service);
        } catch (Exception refused) {
            // The camera keeps working for this persistent app; only the indicator is missing. Logged for acceptance.
            Log.w(HardwareBroker.TAG, "camera indicator service not started", refused);
            if (cameraOpen) manager.notify(IN_USE, inUse(context, readers, consumers));
            else manager.cancel(IN_USE);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int readers = intent == null ? 0 : intent.getIntExtra(EXTRA_READERS, 0);
        int consumers = intent == null ? 0 : intent.getIntExtra(EXTRA_CONSUMERS, 0);
        startForeground(IN_USE, inUse(this, readers, consumers), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    private static void channel(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.channel), NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    static Notification inUse(Context context, int readers, int consumers) {
        PendingIntent stop = PendingIntent.getBroadcast(context, 0, new Intent(context, EmergencyStopReceiver.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Action stopAction = new Notification.Action.Builder(null, context.getString(R.string.stop), stop).build();
        String body = context.getString(R.string.in_use_body, readers, consumers);
        Bundle extras = new Bundle();
        try {
            JSONObject payload = new JSONObject()
                    .put("version", 2)
                    .put("compact", new JSONObject()
                            .put("a", new JSONObject().put("type", "icon").put("pic", "camera").put("tint", true))
                            .put("b", new JSONObject().put("type", "text").put("text", context.getString(R.string.stop))))
                    .put("expanded", new JSONObject()
                            .put("template", "basic")
                            .put("title", context.getString(R.string.in_use_title))
                            .put("body", body)
                            .put("actions", new JSONArray().put("stop"))
                            .put("primaryAction", "stop")
                            .put("accentColor", "#FF6B5E"))
                    .put("tap", "expand")
                    .put("cardPosition", "below")
                    .put("alert", false);
            extras.putString("taku.island.v2", payload.toString());
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
        Bundle pics = new Bundle();
        pics.putParcelable("camera", Icon.createWithResource(context, R.drawable.ic_hardware));
        extras.putBundle("taku.island.pics", pics);
        Bundle actions = new Bundle();
        actions.putParcelable("stop", stopAction);
        extras.putBundle("taku.island.actions", actions);
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_hardware)
                .setContentTitle(context.getString(R.string.in_use_title))
                .setContentText(body)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(stopAction)
                .addExtras(extras)
                .build();
    }

    static Notification estopNotification(Context context) {
        PendingIntent clear = PendingIntent.getActivity(context, 1, new Intent(context, ConfirmActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_hardware)
                .setContentTitle(context.getString(R.string.estop_title))
                .setContentText(context.getString(R.string.estop_body))
                .setOngoing(true)
                .setContentIntent(clear)
                .addAction(new Notification.Action.Builder(null, context.getString(R.string.clear), clear).build())
                .build();
    }
}
