// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;
import android.app.*;
import android.content.*;
import android.provider.Settings;
import org.json.JSONObject;
import org.taku.tryon.common.IslandPayloadV2;

public final class ChoiceIslandTest {
    static int checks;
    static void check(boolean value,String reason){checks++;if(!value)throw new AssertionError(reason);}
    public static void main(String[] args)throws Exception {
        Context c=new Context(); int[] choices={0}; String[] action={""};
        LiveChoiceIsland card=new LiveChoiceIsland(c,(id,rev,a)->{choices[0]++;action[0]=a;});
        check(card.show("first",7)==null,"notification accepted");
        Notification n=c.manager.current;
        check(n.timeout==60000 && n.visibility==Notification.VISIBILITY_SECRET,"TTL and lockscreen privacy");
        check(n.contentIntent==null && n.actions.size()==2,"card body never starts activity");
        check(n.actions.get(0).title().equals("Not now")&&n.actions.get(1).title().equals("Try on"),"explicit labels");
        for(var button:n.actions)check(button.callback().flags()==(PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_ONE_SHOT),"immutable one-shot");
        check(n.deleteIntent==n.actions.get(0).callback(),"swipe shares cancel callback");
        JSONObject payload=new JSONObject((String)n.extras.get(IslandPayloadV2.EXTRA));
        check(payload.toString().contains("accept")&&payload.toString().contains("cancel"),"Island v2 actions");
        Intent accept=n.actions.get(1).callback().intent();
        card.onReceive(c,new Intent("forged").putExtra("id","first").putExtra("revision",7L).putExtra("choice","accept"));
        check(choices[0]==0,"foreign action ignored");
        card.onReceive(c,accept);check(choices[0]==1&&action[0].equals("accept")&&c.manager.current==null,"accept withdraws then calls owner");
        card.onReceive(c,accept);check(choices[0]==1,"replay ignored even with broken platform one-shot");
        card.show("second",8);card.onReceive(c,accept);check(choices[0]==1,"old card cannot answer replacement");
        card.onReceive(c,c.manager.current.deleteIntent.intent());check(choices[0]==2&&action[0].equals("cancel"),"swipe cancel");
        c.manager.enabled=false;check("notifications_disabled".equals(card.show("third",9)),"app notifications disabled");
        c.manager.enabled=true;c.manager.channel=new NotificationChannel(LiveChoiceIsland.CHANNEL,"off",0);
        check("channel_disabled".equals(card.show("third",9)),"channel disabled");
        c.manager.channel=null;c.manager.fail=true;check("notification_unavailable".equals(card.show("third",9)),"presentation failure closes state");
        // Progress channel enabled while only the invitation channel is disabled must open invitation channel settings.
        c.manager.fail=false;c.manager.enabled=true;c.manager.channel=null;c.manager.channels.clear();
        c.manager.channels.put("live_outfit",new NotificationChannel("live_outfit","Progress",NotificationManager.IMPORTANCE_DEFAULT));
        c.manager.channels.put(LiveChoiceIsland.CHANNEL,new NotificationChannel(LiveChoiceIsland.CHANNEL,"Invitations",NotificationManager.IMPORTANCE_NONE));
        check("channel_disabled".equals(LiveChoiceIsland.blocked(c.manager)),"disabled invitation channel reported even when progress channel is enabled");
        Intent channelRoute=MainActivityRouting.reminderSettingsIntent(c.getPackageName(),"channel_disabled");
        check(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS.equals(channelRoute.getAction())
            && c.getPackageName().equals(channelRoute.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            && LiveChoiceIsland.CHANNEL.equals(channelRoute.getStringExtra(Settings.EXTRA_CHANNEL_ID)),
            "channel_disabled opens invitation channel notification settings");
        Intent appRoute=MainActivityRouting.reminderSettingsIntent(c.getPackageName(),"notifications_disabled");
        check(Settings.ACTION_APP_NOTIFICATION_SETTINGS.equals(appRoute.getAction())
            && c.getPackageName().equals(appRoute.getStringExtra(Settings.EXTRA_APP_PACKAGE)),
            "notifications_disabled opens app notification settings");
        for(String grantState:new String[]{"ready","not_authorized","quiet_hours","cooldown"}){
            Intent grantRoute=MainActivityRouting.reminderSettingsIntent(c.getPackageName(),grantState);
            check(Intent.ACTION_VIEW.equals(grantRoute.getAction())
                && ("taku-agent://proactive-events?source="+ReminderConnection.SOURCE).equals(String.valueOf(grantRoute.getData())),
                "grant state "+grantState+" keeps Proactivity deep link");
        }
        card.close();check(c.receivers.isEmpty(),"receiver released");
        System.out.println(checks+" observer-owned Island v2 assertions passed");
    }
}
