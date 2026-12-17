package org.agentos.lab;
import java.time.ZoneId;
import org.json.*;

/** Isolated production bus on ART, with private in-process state and no live task sink. */
public final class CalendarBusDeviceTest {
    static final class State implements ProactiveEventBus.Persistence {
        JSONObject state;
        public JSONObject load() throws Exception {return state;}
        public void save(JSONObject value) throws Exception {state=new JSONObject(value.toString());}
    }
    public static void main(String[] ignored) throws Exception {
        long now=System.currentTimeMillis();
        ProactiveEventBus bus=new ProactiveEventBus(new State(),()->now,ZoneId.of("UTC"));
        String thread="00000000-0000-4000-8000-000000000043";
        bus.setBinding(ProactiveEventBus.Caller.user(),new JSONObject().put("threadId",thread).put("source","calendar").put("matchKey","*").put("cadence","immediate").put("permissionMode","readOnly"));
        JSONObject fields=new JSONObject().put("eventId",42).put("calendarId",1).put("begin",now+600000).put("end",now+1200000)
            .put("title","[Taku-Test] ART bus").put("meetingLink","https://meet.google.com/abc-defg-hij")
            .put("conflictCount",1).put("conflictTitles",new JSONArray().put("[Taku-Test] overlap"));
        var normalized=ProactiveEventSources.calendar(fields,now);
        if(!normalized.payload().getString("meetingLink").startsWith("https://meet.google.com/")||normalized.payload().getInt("conflictCount")!=1)throw new AssertionError("context");
        JSONObject delivered=bus.publish(ProactiveEventBus.Producer.firstParty("org.agentos.assistant",null),"calendar",normalized.matchKey(),normalized.dedupeKey(),normalized.payload());
        if(delivered.getInt("deliveries")!=1)throw new AssertionError("delivery");
        if(!bus.publish(ProactiveEventBus.Producer.firstParty("org.agentos.assistant",null),"calendar",normalized.matchKey(),normalized.dedupeKey(),normalized.payload()).getBoolean("duplicate"))throw new AssertionError("dedupe");
        JSONObject payload=bus.snapshot().getJSONArray("events").getJSONObject(0).getJSONObject("payload");
        if(payload.getInt("conflictCount")!=1||!payload.getJSONArray("conflictTitles").getString(0).equals("[Taku-Test] overlap"))throw new AssertionError("verbatim context");
        if(bus.flushDue(at->"calendar-art-acceptance").size()!=1)throw new AssertionError("wake");
        System.out.println("CalendarBusDeviceTest: 5 production ART checks passed; no live bindings or tasks created");
    }
}
