package org.agentos.assistant;

import org.json.*;

/** Real request-boundary validation; Android APIs are linked but never called. */
public final class CalendarInputTest {
    interface Call {void run() throws Exception;}
    static int checks;
    static void rejected(Call call) throws Exception {
        try {call.run();throw new AssertionError("Invalid request accepted");}
        catch(IllegalArgumentException|JSONException expected){checks++;}
    }
    public static void main(String[] args) throws Exception {
        if(CalendarStore.number(new JSONObject().put("n",1),"n")!=1)throw new AssertionError("integer");checks++;
        if(CalendarStore.number(new JSONObject().put("n",1800000000000L),"n")!=1800000000000L)throw new AssertionError("long");checks++;
        for(Object value:new Object[]{"1",1.5,true,JSONObject.NULL})rejected(()->CalendarStore.number(new JSONObject().put("n",value),"n"));
        rejected(()->CalendarStore.number(new JSONObject(),"missing"));
        rejected(()->CalendarStore.call(null,"rsvp",new JSONObject()));
        rejected(()->CalendarStore.call(null,"delete",new JSONObject().put("eventId",1).put("title","wrong")));
        rejected(()->CalendarStore.call(null,"create",new JSONObject().put("rrule","FREQ=DAILY")));
        rejected(()->CalendarStore.call(null,"respond",new JSONObject().put("eventId",1).put("response","maybe")));
        rejected(()->CalendarStore.call(null,"respond",new JSONObject().put("eventId",0).put("response","accepted")));
        rejected(()->CalendarStore.call(null,"find_free_slots",new JSONObject().put("emails",new JSONArray().put("not-an-email"))));
        System.out.println("CalendarInputTest: "+checks+" checks passed (production input validation; no Android calls)");
    }
}
