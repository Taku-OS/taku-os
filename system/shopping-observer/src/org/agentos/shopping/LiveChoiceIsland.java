// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import java.util.List;
import java.util.UUID;
import org.taku.tryon.common.IslandPayloadV2;

/** One active LIVE suggestion. No activity, service launch or content intent on card taps. */
final class LiveChoiceIsland extends BroadcastReceiver {
    static final long TTL_MS=60_000;
    static final String CHANNEL="live_outfit_choices";
    private static final int NOTIFICATION=1;
    private static final String TAG="live-outfit";
    private final Context context;
    private final NotificationManager notifications;
    private final Listener listener;
    private final String action="org.agentos.shopping.LIVE_CHOICE."+UUID.randomUUID();
    private String current;
    private long revision;
    interface Listener {void choice(String id,long revision,String action);}

    LiveChoiceIsland(Context context,Listener listener) {
        this.context=context;
        this.listener=listener;
        notifications=context.getSystemService(NotificationManager.class);
        context.registerReceiver(this,new IntentFilter(action),Context.RECEIVER_NOT_EXPORTED);
    }

    static String blocked(NotificationManager manager) {
        try {
            if(manager==null || !manager.areNotificationsEnabled())return "notifications_disabled";
            NotificationChannel channel=manager.getNotificationChannel(CHANNEL);
            return channel!=null && channel.getImportance()==NotificationManager.IMPORTANCE_NONE
                ? "channel_disabled" : null;
        } catch(RuntimeException unavailable) { return "notification_unavailable"; }
    }

    String show(String id,long policyRevision) {
        try {
            String error=blocked(notifications);
            if(error!=null)return error;
            notifications.createNotificationChannel(new NotificationChannel(CHANNEL,
                "LIVE try-on suggestions",NotificationManager.IMPORTANCE_DEFAULT));
            Bundle buttons=new Bundle();
            Notification.Builder builder=new Notification.Builder(context,CHANNEL)
                .setSmallIcon(R.drawable.tryon_island_mark).setOngoing(true)
                .setVisibility(Notification.VISIBILITY_SECRET).setTimeoutAfter(TTL_MS)
                .setContentTitle("See how the host’s outfit looks on you?").setContentText(ReminderConnection.CONSENT_SUMMARY)
                .setStyle(new Notification.BigTextStyle().bigText(ReminderConnection.CONSENT_SUMMARY));
            List<String> keys=List.of("cancel","accept");
            for(String key:keys){
                Intent intent=new Intent(action).setPackage(context.getPackageName())
                    .setIdentifier(id+"/"+key).putExtra("id",id).putExtra("revision",policyRevision)
                    .putExtra("choice",key);
                PendingIntent callback=PendingIntent.getBroadcast(context,0,intent,
                    PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_ONE_SHOT);
                if("cancel".equals(key))builder.setDeleteIntent(callback);
                String label="accept".equals(key)?"Try on":"Not now";
                Notification.Action button=new Notification.Action.Builder((Icon)null,label,callback).build();
                builder.addAction(button);
                buttons.putParcelable(key,button);
            }
            Bundle extras=new Bundle();
            extras.putString(IslandPayloadV2.EXTRA,IslandPayloadV2.build("Try on?","See how the host’s outfit looks on you?",ReminderConnection.CONSENT_SUMMARY,keys,"accept",true,(int)(TTL_MS/1000)));
            extras.putBundle(IslandPayloadV2.ACTIONS,buttons);
            current=id;revision=policyRevision;
            notifications.notify(TAG,NOTIFICATION,builder.addExtras(extras).build());
            return null;
        }catch(RuntimeException unavailable){
            dismiss(id);
            return "notification_unavailable";
        }
    }

    @Override public void onReceive(Context c,Intent intent) {
        String id=intent.getStringExtra("id"),choice=intent.getStringExtra("choice");
        if(!action.equals(intent.getAction()) || current==null || !current.equals(id)
                || revision!=intent.getLongExtra("revision",-1)
                || !("cancel".equals(choice)||"accept".equals(choice)))return;
        dismiss(id);
        listener.choice(id,revision,choice);
    }
    void dismiss(String id) {
        if(current==null || !current.equals(id))return;
        current=null;
        try{notifications.cancel(TAG,NOTIFICATION);}catch(RuntimeException ignored){}
    }
    void dismissCurrent(){dismiss(current);}
    void close(){dismiss(current);context.unregisterReceiver(this);}
}
