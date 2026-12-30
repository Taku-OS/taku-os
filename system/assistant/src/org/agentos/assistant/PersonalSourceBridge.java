package org.agentos.assistant;

import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.provider.CalendarContract;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Purpose-specific projections for the Memory APK, independent of conversation subscriptions. */
final class PersonalSourceBridge {
    private static final String MEMORY = "org.agentos.memory";
    private static final long WEEK = 7L * 86400000L;
    private PersonalSourceBridge() {}

    static JSONObject read(Context context, String method, JSONObject params) throws Exception {
        var pm = context.getPackageManager();
        int caller = Binder.getCallingUid();
        if (caller != pm.getPackageUid(MEMORY, 0) || pm.checkSignatures(caller, android.os.Process.myUid())
                != PackageManager.SIGNATURE_MATCH) throw new SecurityException("MEMORY_ONLY");
        long identity = Binder.clearCallingIdentity();
        try {
            if (method.equals("personalCalendar")) return calendar(context, params);
            if(method.equals("personalTaskResult")){
                var request=new JSONObject(params,new String[]{"taskId","at","memoryId","memoryNudge"});
                return NativeClient.exchange(request.put("op","memory").put("action",method),5000);
            }
            return NativeClient.exchange(new JSONObject().put("op","memory").put("action","personalTasks")
                    .put("ids",params.getJSONArray("ids")),5000);
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    // Times identify an instance of a recurring event. Revalidation only queries the
    // selected event IDs. Titles are for display and never become Memory records.
    private static JSONObject calendar(Context context, JSONObject params) throws Exception {
        if (!CalendarEventSource.canRead(context))
            return new JSONObject().put("state","permission");
        long now=System.currentTimeMillis(), until=now+WEEK;
        var range=CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(range, now);
        ContentUris.appendId(range, until);
        String where=CalendarContract.Instances.VISIBLE+"=1";
        JSONArray ids=params.optJSONArray("ids");
        String[] args=null;
        if (ids!=null) {
            if (ids.length()<1 || ids.length()>32) throw new IllegalArgumentException("INVALID_SELECTION");
            args=new String[ids.length()];
            for(int i=0;i<args.length;i++)args[i]=Long.toString(ids.getLong(i));
            where+=" AND event_id IN ("+String.join(",",java.util.Collections.nCopies(args.length,"?"))+")";
        }
        int offset=ids==null?Math.max(0,params.optInt("offset")):0;
        JSONArray items=new JSONArray();
        boolean more=false;
        String[] columns={CalendarContract.Instances.CALENDAR_ID, CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.TITLE,
                CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.SELF_ATTENDEE_STATUS,
                CalendarContract.Instances.STATUS, CalendarContract.Instances.HAS_ALARM,
                CalendarContract.Instances.CALENDAR_DISPLAY_NAME};
        try(var rows=context.getContentResolver().query(range.build(),columns,where,args,"begin ASC,event_id ASC")){
            if(rows==null)return new JSONObject().put("state","unavailable");
            while(rows.moveToNext()){
                long begin=rows.getLong(2),end=rows.getLong(3);
                var instance=new CalendarEventWindow.Instance(rows.getLong(1),begin,rows.getInt(5)!=0,
                        rows.getInt(6)==CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED);
                if(!CalendarEventWindow.eligible(instance) || rows.getInt(7)==CalendarContract.Events.STATUS_CANCELED
                        || begin<=now || begin>until || end<=begin)continue;
                if (ids!=null && !params.getJSONObject("starts").has(instance.eventId()+":"+begin))continue;
                if(offset-->0)continue;
                if(items.length()==40){more=true;break;}
                String title=rows.isNull(4)?"":rows.getString(4);
                items.put(new JSONObject().put("calendarId",rows.getLong(0)).put("eventId",instance.eventId())
                        .put("begin",begin).put("end",end).put("hasAlarm",rows.getInt(8)!=0)
                        .put("calendarName",rows.isNull(9)?"":rows.getString(9))
                        .put("title",title.substring(0,Math.min(160,title.length()))));
            }
        }
        if(items.length()>0){
            resolveAlerts(context,items);
            coordinate(context,items);
        }
        if (!CalendarEventSource.canRead(context))return new JSONObject().put("state","permission");
        return new JSONObject().put("state","ready").put("items",items).put("more",more);
    }

    // HAS_ALARM includes email and SMS. Only device/default alerts before
    // the start can stand in for a local reminder. Query the instances in bulk.
    private static void resolveAlerts(Context context,JSONArray items)throws Exception{
        Set<String> events=new java.util.HashSet<>(),local=new java.util.HashSet<>();
        for(int i=0;i<items.length();i++){
            var item=items.getJSONObject(i);
            if(item.getBoolean("hasAlarm"))events.add(item.getString("eventId"));
        }
        if(events.isEmpty())return;
        var uri=CalendarContract.Reminders.CONTENT_URI;
        String filter="event_id IN ("+String.join(",",java.util.Collections.nCopies(events.size(),"?"))+")";
        try(var c=context.getContentResolver().query(uri,new String[]{"event_id","method","minutes"},
                filter,events.toArray(new String[0]),null)){
            if(c==null)throw new java.io.IOException("REMINDERS_UNAVAILABLE");
            while(c.moveToNext()){
                int method=c.getInt(1),minutes=c.getInt(2);
                if((method==CalendarContract.Reminders.METHOD_ALERT || method==CalendarContract.Reminders.METHOD_DEFAULT)
                        && (minutes>=0 || minutes==CalendarContract.Reminders.MINUTES_DEFAULT))local.add(c.getString(0));
            }
        }
        for(int i=0;i<items.length();i++){
            var row=items.getJSONObject(i);
            row.put("hasAlarm",local.contains(row.getString("eventId")));
        }
    }

    private static void coordinate(Context context,JSONArray items)throws Exception{
        JSONArray instances=new JSONArray();
        for(int i=0;i<items.length();i++){
            var row=items.getJSONObject(i);
            instances.put(new JSONObject(row,new String[]{"calendarId","eventId","begin","end"}));
        }
        JSONObject delivery;
        try{
            delivery=NativeClient.exchange(new JSONObject().put("op","memory").put("action","calendarDelivery")
                    .put("instances",instances),2000);
        }catch(Exception unavailable){
            // No visible task is established. The user's explicit calendar alert stays eligible.
            for(int i=0;i<items.length();i++)items.getJSONObject(i).put("subscription","unavailable");
            return;
        }
        Set<String> visible=new java.util.HashSet<>();
        for(var notice:context.getSystemService(android.app.NotificationManager.class).getActiveNotifications())
            if(notice.getId()==1 && "codex_tasks".equals(notice.getNotification().getChannelId()))visible.add(notice.getTag());
        for(int i=0;i<items.length();i++){
            var row=items.getJSONObject(i);
            var info=delivery.getJSONObject("cal:"+row.getLong("eventId")+":"+row.getLong("begin"));
            String status=info.optBoolean("possible")?"possible":"none";
            var tasks=info.getJSONArray("tasks");
            for(int j=0;j<tasks.length();j++)if(visible.contains("task-"+tasks.getString(j)))status="delivered";
            row.put("subscription",status);
        }
    }
}
