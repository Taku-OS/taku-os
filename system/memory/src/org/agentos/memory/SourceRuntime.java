package org.agentos.memory;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import org.json.JSONObject;

/** The calendar owns the data. Re-read the selected instances at wake-up, never the alarm extras. */
public final class SourceRuntime extends BroadcastReceiver {
    static final String CHANNEL="calendar_selected";
    static void watchCalendarAccess(Context context){
        // Revoking READ_CALENDAR kills Assistant. Observe its mode from the
        // separate Memory UID. Either edge invalidates grants from the old mode,
        // including a revoke/regrant coalesced before the callback runs.
        String assistant="org.agentos.assistant";
        var ops=context.getSystemService(android.app.AppOpsManager.class);
        ops.startWatchingMode(
                android.app.AppOpsManager.OPSTR_READ_CALENDAR,assistant,(op,pkg)->{
            if(!assistant.equals(pkg) || !android.app.AppOpsManager.OPSTR_READ_CALENDAR.equals(op))return;
            try{MemoryStore.get(context).sources.revokeCalendar();}
            catch(Exception error){android.util.Log.e("TakuMemory","Could not revoke calendar watches: "+org.agentos.notebook.LibraryAccess.code(error));}
        });
        String notifications=android.app.AppOpsManager.permissionToOp(android.Manifest.permission.POST_NOTIFICATIONS);
        if(notifications!=null)ops.startWatchingMode(notifications,context.getPackageName(),(op,pkg)->{
            if(context.getPackageName().equals(pkg) && notifications.equals(op)
                    && SourceDecisions.hasWatches(context) && context.getSystemService(NotificationManager.class).areNotificationsEnabled())
                new Thread(()->refresh(MemoryStore.get(context)),"calendar-notifications-enabled").start();
        });
    }

    public static final class ProposalPosted extends BroadcastReceiver {
        @Override public void onReceive(Context context,Intent intent){
            if("org.agentos.memory.PROPOSAL_POSTED".equals(intent.getAction()) && SourceDecisions.hasWatches(context))
                wake(this,context);
        }
    }

    // CalendarProvider runs under a different UID. A change is only a wake-up:
    // no record ID, time, user content or action is accepted from the broadcast.
    public static final class CalendarChanged extends BroadcastReceiver {
        @Override public void onReceive(Context context,Intent intent){
            if(!Intent.ACTION_PROVIDER_CHANGED.equals(intent.getAction())
                    || !android.provider.CalendarContract.CONTENT_URI.equals(intent.getData()))return;
            if(!SourceDecisions.hasWatches(context))return;
            wake(this,context);
        }
    }
    @Override public void onReceive(Context context,Intent intent){
        wake(this,context);
    }

    private static void wake(BroadcastReceiver receiver,Context context){
        var pending=receiver.goAsync();
        new Thread(()->{
            try{refresh(MemoryStore.get(context));}
            finally{pending.finish();}
        },"memory-calendar").start();
    }

    static void refresh(MemoryStore store){
        if(!org.agentos.notebook.LibraryAccess.readable(store.context)){
            org.agentos.notebook.LibraryAccess.whenReadable(store.context,()->refresh(store));
            return;
        }
        try{
            if(store.sources.active()){
                store.sources.refresh();
                store.context.getContentResolver().notifyChange(PersonalDecisions.URI,null);
            }
        }catch(Exception unavailable){
            android.util.Log.w("TakuMemory","Personal source refresh deferred: "+unavailable.getClass().getSimpleName());
        }
    }

    // Android kills stable provider dependants on permission revocation.
    // A failed read is recoverable and must not kill the permission observer.
    static android.os.Bundle gateway(Context context,String method,JSONObject params)throws Exception{
        try(var client=context.getContentResolver().acquireUnstableContentProviderClient(
                Uri.parse("content://org.agentos.assistant.memory-gateway"))){
            if(client==null)throw new java.io.IOException("SOURCE_UNAVAILABLE");
            return client.call(method,params.toString(),null);
        }
    }

    static final class AndroidPort implements SourceDecisions.Port {
        private final Context context;
        AndroidPort(Context context){this.context=context;}

        @Override public JSONObject read(String method,JSONObject params)throws Exception{
            var answer=gateway(context,method,params);
            if(answer==null)throw new java.io.IOException("SOURCE_UNAVAILABLE");
            var result=new JSONObject(answer.getString("result","{}"));
            if(!result.optBoolean("ok"))throw new java.io.IOException("SOURCE_UNAVAILABLE");
            return result.getJSONObject("result");
        }

        @Override public void alarm(long at){
            AlarmManager alarms=context.getSystemService(AlarmManager.class);
            var wake=PendingIntent.getBroadcast(context,0,new Intent(context,SourceRuntime.class),
                    PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            if(at==0)alarms.cancel(wake);
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,wake);
        }

        @Override public String remind(String key,long remaining){
            var manager=context.getSystemService(NotificationManager.class);
            if(!manager.areNotificationsEnabled())return "blocked";
            manager.createNotificationChannel(new NotificationChannel(CHANNEL,context.getString(R.string.source_calendar),
                    NotificationManager.IMPORTANCE_DEFAULT));
            if(manager.getNotificationChannel(CHANNEL).getImportance()==NotificationManager.IMPORTANCE_NONE)return "blocked";
            var open=new Intent().setClassName(context,"org.agentos.memory.MemoryActivity").putExtra("page","sources");
            var link=PendingIntent.getActivity(context,408,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            // No user data in the shade or in the pending intent. A tap rechecks the source.
            var notification=new Notification.Builder(context,CHANNEL).setSmallIcon(R.drawable.taku_brand_mark)
                    .setContentTitle(context.getString(R.string.source_due)).setContentText(context.getString(R.string.source_tap))
                    .setContentIntent(link).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setTimeoutAfter(remaining).setOnlyAlertOnce(true).build();
            try{manager.notify(key,408,notification);return "posted";}
            catch(SecurityException denied){return "blocked";}
        }

        @Override public void cancel(String key){context.getSystemService(NotificationManager.class).cancel(key,408);}
        @Override public void changed(){context.getContentResolver().notifyChange(PersonalDecisions.URI,null);}
        @Override public boolean pluginAvailable(){
            try{return context.getPackageManager().getApplicationInfo("org.agentos.proactivity",0).enabled;}
            catch(android.content.pm.PackageManager.NameNotFoundException absent){return false;}
        }
    }
}
