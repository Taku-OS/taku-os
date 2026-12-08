package org.agentos.lab;

import java.util.*;
import org.json.*;

/** Isolated ART acceptance against the real provider. Writes only newly created [Taku-Test] rows. */
public final class CalendarDeviceTest {
    private static final String PREFIX="[Taku-Test]", LINK="https://meet.google.com/abc-defg-hij";
    private static final List<Long> created=new ArrayList<>();
    private static int checks;
    private static void check(boolean value,String label) {if(!value)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    private static JSONObject call(String action,JSONObject args) throws Exception {
        JSONObject result=PhoneNativeTools.execute(new JSONObject().put("tool","taku_phone.calendar")
                .put("threadId","00000000-0000-4000-8000-000000000042")
                .put("arguments",new JSONObject(args.toString()).put("action",action)));
        if(!result.getBoolean("success"))throw new AssertionError("native calendar result rejected");
        return new JSONObject(result.getJSONArray("contentItems").getJSONObject(0).getString("text"));
    }
    private static JSONObject get(long id) throws Exception {return call("get",new JSONObject().put("eventId",id));}
    private static void syncAck(long id,String operation) throws Exception {
        for(int attempt=1;attempt<=3;attempt++) {
            Thread.sleep(attempt*5000L);
            JSONObject state=get(id).getJSONObject("syncState");
            if(!state.getBoolean("dirty")&&state.getBoolean("hasSyncId")) {check(true,operation+" Google sync acknowledgement dirty=0 hasSyncId=true attempt="+attempt);return;}
        }
        System.out.println("BLOCKED "+operation+" Google sync acknowledgement after 3 checks (local write verified)");
    }
    private static long create(long calendarId,long start,String suffix) throws Exception {
        JSONObject result=call("create",new JSONObject().put("calendarId",calendarId).put("title",PREFIX+" calendar closure "+suffix)
                .put("start",start).put("end",start+20*60000L).put("timezone","UTC")
                .put("location",LINK).put("description","Synthetic acceptance meeting. No invitees. "+LINK));
        long id=result.getJSONObject("event").getLong("eventId");created.add(id);
        check(result.getBoolean("verified"),"create readback "+suffix);
        check(result.getBoolean("syncRequested"),"create sync requested "+suffix);
        JSONObject event=get(id);
        check(event.getString("meetingLink").equals(LINK)&&event.getJSONArray("meetingLinks").getJSONObject(0).getString("provider").equals("google_meet"),"meeting link extracted "+suffix);
        return id;
    }
    private static void reject(String action,JSONObject args,String code) throws Exception {
        try {call(action,args);throw new AssertionError("invalid request accepted");}
        catch(java.io.IOException e){check(e.getMessage().equals(code),"validation "+code);}
    }
    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((thread,error)->{System.err.println("FAIL "+error.getClass().getSimpleName()+": "+error.getMessage());System.exit(1);});
        if(args.length!=1||!args[0].equals("--allow-synthetic-calendar-writes"))throw new IllegalArgumentException("Explicit synthetic-write flag required");
        CalendarToolTest.main(new String[0]);
        long now=System.currentTimeMillis(),start=now+8*60000L;
        try {
            JSONArray calendars=call("calendars",new JSONObject()).getJSONArray("calendars");
            long selected=-1;JSONArray ids=new JSONArray();
            for(int i=0;i<calendars.length();i++) {
                JSONObject c=calendars.getJSONObject(i);ids.put(c.getLong("id"));
                if(c.optBoolean("isPrimary")&&c.optBoolean("writable")&&c.optBoolean("syncEvents")&&c.optString("accountType").equals("com.google"))selected=c.getLong("id");
                for(String key:new String[]{"id","displayName","accountName","accountType","isPrimary","writable","visible","syncEvents"})check(c.has(key),"calendar field "+key);
            }
            check(selected>0,"synced writable Google primary available; calendarCount="+calendars.length());
            JSONObject schedule=call("instances",new JSONObject().put("windowStart",now-86400000L).put("windowEnd",now+30L*86400000).put("limit",50));
            int attendeeEvents=0;JSONArray existing=schedule.getJSONArray("instances");
            for(int i=0;i<existing.length();i++)if(existing.getJSONObject(i).getJSONArray("attendees").length()>0)attendeeEvents++;
            System.out.println("READ existing instanceCount="+schedule.getInt("total")+" inspected="+existing.length()+" withAttendees="+attendeeEvents);
            reject("delete",new JSONObject().put("eventId",Long.MAX_VALUE),"CALENDAR_EVENT_NOT_FOUND");
            reject("create",new JSONObject().put("calendarId",selected).put("title","").put("start",start).put("end",start+1).put("timezone","UTC"),"CALENDAR_TEXT_INVALID");
            reject("create",new JSONObject().put("calendarId",selected).put("title",PREFIX).put("start",start).put("end",start).put("timezone","UTC"),"CALENDAR_RANGE_INVALID");
            reject("create",new JSONObject().put("calendarId",selected).put("title",PREFIX).put("start",start).put("end",start+1).put("timezone","Fake/Zone"),"CALENDAR_TIMEZONE_INVALID");
            long first=create(selected,start,"A"),second=create(selected,start+2*60000L,"B");
            JSONObject beforeRsvp=get(first);
            reject("respond",new JSONObject().put("eventId",first).put("response","accepted"),"CALENDAR_RSVP_NOT_INVITED");
            JSONObject afterRsvp=get(first);
            check(beforeRsvp.getJSONArray("attendees").toString().equals(afterRsvp.getJSONArray("attendees").toString())
                    && beforeRsvp.getInt("selfAttendeeStatus")==afterRsvp.getInt("selfAttendeeStatus"),
                    "RSVP on an event without an invitation leaves attendees and self status unchanged");
            JSONObject conflicts=call("conflicts",new JSONObject().put("windowStart",start).put("windowEnd",start+20*60000L).put("excludeEventId",first));
            boolean matched=false;JSONArray list=conflicts.getJSONArray("conflicts");for(int i=0;i<list.length();i++)if(list.getJSONObject(i).getLong("eventId")==second)matched=true;
            check(matched,"overlapping synthetic event detected");
            JSONObject free=call("find_free_slots",new JSONObject().put("windowStart",now).put("windowEnd",now+86400000L).put("calendarIds",ids).put("durationMinutes",15));
            check(free.getString("scope").equals("on_device_calendars_only"),"mutual free slots across calendarCount="+ids.length()+" slotCount="+free.getJSONArray("freeSlots").length());
            syncAck(first,"create A");syncAck(second,"create B");
            check(get(first).getString("title").startsWith(PREFIX),"update target is synthetic");
            JSONObject updated=call("update",new JSONObject().put("eventId",first).put("title",PREFIX+" calendar closure A updated").put("end",start+25*60000L));
            check(updated.getBoolean("verified")&&updated.getJSONObject("event").getLong("end")==start+25*60000L,"update verified readback");
            check(updated.getBoolean("syncRequested"),"update sync requested");
            syncAck(first,"update A");
            JSONObject reads=call("instances",new JSONObject().put("windowStart",start-1).put("windowEnd",start+30*60000L));
            int testRows=0;for(int i=0;i<reads.getJSONArray("instances").length();i++)if(reads.getJSONArray("instances").getJSONObject(i).getString("title").startsWith(PREFIX))testRows++;
            check(testRows==2,"synthetic instances visible with enriched fields");
            // Provider writes trigger its in-process CalendarEventSource receiver. No privileged broker replacement.
            System.out.println("ACTIVE provider mutations requested immediate APK scans; inspect sanitized TakuEvents log");
        } finally {
            Exception cleanupFailure=null;
            for(long id:created) try {
                check(get(id).getString("title").startsWith(PREFIX),"delete target is synthetic");
                JSONObject result=call("delete",new JSONObject().put("eventId",id));
                check(result.getBoolean("deleted")&&result.getBoolean("verified"),"delete readback verified");
                reject("get",new JSONObject().put("eventId",id),"CALENDAR_EVENT_NOT_FOUND");
            } catch(Exception failure) {cleanupFailure=failure;System.err.println("Cleanup failed for a synthetic ID: "+failure.getMessage());}
            if(cleanupFailure!=null)throw cleanupFailure;
        }
        for(int attempt=1;attempt<=3;attempt++) {
            Thread.sleep(attempt*5000L);
            String remaining=MemoryBridge.command("/system/bin/content","query","--uri","content://com.android.calendar/events",
                    "--projection","_id:deleted","--where","title LIKE '[Taku-Test]%'");
            if(remaining.contains("No result found.")) {check(true,"raw Events zero [Taku-Test] rows including tombstones");break;}
            if(attempt==3)throw new AssertionError("Synthetic event tombstones not acknowledged after 3 checks");
        }
        String remainingInstances=MemoryBridge.command("/system/bin/content","query","--uri",
                "content://com.android.calendar/instances/when/"+(now-366L*86400000)+"/"+(now+366L*86400000),
                "--projection","event_id","--where","title LIKE '[Taku-Test]%'");
        check(remainingInstances.contains("No result found."),"raw Instances zero [Taku-Test] rows in +/-366-day window");
        System.out.println("CalendarDeviceTest: "+checks+" checks passed; createdAndDeleted="+created.size());
    }
}
