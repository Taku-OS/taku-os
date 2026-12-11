package org.agentos.assistant;

import android.database.Cursor;
import android.provider.CalendarContract.Attendees;
import java.lang.reflect.Proxy;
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
        localInvitation();
        long start = 1800000000000L;
        JSONObject legacy = new JSONObject().put("start", start).put("end", start + 1000L)
                .put("title", "t".repeat(501)).put("description", "d".repeat(8001))
                .put("location", "l".repeat(2001)).put("timezone", "").put("allDay", false);
        JSONObject delta = CalendarStore.mutationFields(new JSONObject().put("end", start + 2000L), legacy);
        if (delta.length() != 1 || delta.getLong("end") != start + 2000L)
            throw new AssertionError("Edit preserves untouched legacy fields");
        checks++;
        rejected(() -> CalendarStore.mutationFields(new JSONObject().put("description", "d".repeat(8001)), legacy));
        rejected(() -> CalendarStore.mutationFields(new JSONObject().put("start", start + 2000L), legacy));
        System.out.println("CalendarInputTest: "+checks+" checks passed (production input validation; no Android calls)");
    }

    private static void localInvitation() throws Exception {
        String owner = CalendarStore.localRsvpOwner("me@example.com", "Me@Example.com", "host@example.com");
        if (!"Me@Example.com".equals(owner)) throw new AssertionError("preserve calendar owner address");
        checks++;
        notInvited(() -> CalendarStore.localRsvpOwner("me@example.com", "shared@example.com", "host@example.com"));
        notInvited(() -> CalendarStore.localRsvpOwner("me@example.com", owner, "me@example.com"));
        notInvited(() -> CalendarStore.localRsvpAttendee(attendeeRows(), owner));

        Object[] guest = {1L, "guest@example.com", Attendees.RELATIONSHIP_ATTENDEE};
        Object[] organizer = {2L, owner, Attendees.RELATIONSHIP_ORGANIZER};
        Object[] invitee = {3L, owner, Attendees.RELATIONSHIP_ATTENDEE};
        notInvited(() -> CalendarStore.localRsvpAttendee(attendeeRows(guest), owner));
        notInvited(() -> CalendarStore.localRsvpAttendee(attendeeRows(guest, organizer), owner));
        notInvited(() -> CalendarStore.localRsvpAttendee(attendeeRows(invitee, invitee), owner));
        if (CalendarStore.localRsvpAttendee(attendeeRows(guest, invitee), owner) != 3L)
            throw new AssertionError("respond to the owner's existing invitation");
        checks++;
    }

    private static Cursor attendeeRows(Object[]... rows) {
        int[] row = {-1};
        return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "moveToNext" -> ++row[0] < rows.length;
                    case "getLong", "getString", "getInt" -> rows[row[0]][(int) args[0]];
                    default -> throw new AssertionError(method.getName());
                });
    }

    private static void notInvited(Call call) throws Exception {
        try {
            call.run();
            throw new AssertionError("RSVP accepted without an invitation");
        } catch (IllegalArgumentException expected) {
            if (!"CALENDAR_RSVP_NOT_INVITED".equals(expected.getMessage())) throw expected;
            checks++;
        }
    }
}
