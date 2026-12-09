package org.agentos.assistant;

import android.accounts.Account;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CalendarContract;
import android.provider.CalendarContract.*;
import org.json.*;
import java.time.Instant;
import java.util.*;

/** Bounded access to the real on-device calendar store; never impersonates a sync adapter. */
final class CalendarStore {
    private static final int MAX_INSTANCES = 10000;
    private static final String[] EVENT_FIELDS = {Events._ID,Events.CALENDAR_ID,Events.TITLE,Events.DTSTART,Events.DTEND,
            Events.EVENT_TIMEZONE,Events.ALL_DAY,Events.EVENT_LOCATION,Events.DESCRIPTION,Events.ORGANIZER,
            Events.SELF_ATTENDEE_STATUS,Events.DIRTY,Events._SYNC_ID,Events.DELETED,Events.RRULE,Events.RDATE,Events.AVAILABILITY};
    record Instance(long calendarId, CalendarLogic.Busy busy) {}
    static JSONObject call(Context context, String method, JSONObject in) throws Exception {
        allowed(method,in);
        return switch (method) {
            case "conflicts", "find_free_slots" -> intervals(context,method,in);
            case "respond" -> respond(context,in);
            case "oauth_status" -> CalendarOAuthStore.status(context);
            case "oauth_configure" -> CalendarOAuthStore.configure(context,in);
            case "oauth_start" -> CalendarOAuthStore.start(context,in);
            case "oauth_complete" -> CalendarOAuthStore.complete(context,in);
            case "oauth_clear" -> CalendarOAuthStore.clear(context);
            default -> callLocal(context, method, in);
        };
    }

    private static synchronized JSONObject callLocal(Context context, String method, JSONObject in) throws Exception {
        return switch (method) {
            case "calendars" -> new JSONObject().put("calendars",calendars(context));
            case "instances" -> instances(context,in);
            case "get" -> event(context,id(in,"eventId"),true);
            case "approval_event" -> approvalEvent(context,id(in,"eventId"));
            case "create", "update", "delete" -> mutate(context,method,in);
            default -> throw new IllegalArgumentException("CALENDAR_ACTION_UNSUPPORTED");
        };
    }
    private static void allowed(String method, JSONObject in) {
        Set<String> keys = switch(method) {
            case "calendars", "oauth_status", "oauth_clear" -> Set.of();
            case "get", "delete", "approval_event" -> Set.of("eventId");
            case "instances" -> Set.of("windowStart","windowEnd","calendarIds","offset","limit");
            case "conflicts" -> Set.of("windowStart","windowEnd","calendarIds","excludeEventId","includeAllDay");
            case "find_free_slots" -> Set.of("windowStart","windowEnd","calendarIds","durationMinutes","includeAllDay","emails");
            case "create" -> Set.of("calendarId","title","start","end","timezone","allDay","location","description","attendees");
            case "update" -> Set.of("eventId","title","start","end","timezone","allDay","location","description");
            case "respond" -> Set.of("eventId","response");
            case "oauth_configure" -> Set.of("clientId","clientSecret","accountEmail");
            case "oauth_start" -> Set.of("redirectUri");
            case "oauth_complete" -> Set.of("state","code","accountEmail");
            default -> throw new IllegalArgumentException("CALENDAR_ACTION_UNSUPPORTED");
        };
        for (Iterator<String> it=in.keys();it.hasNext();) if(!keys.contains(it.next())) throw new IllegalArgumentException("CALENDAR_PARAMETER_UNSUPPORTED");
    }
    static long number(JSONObject in,String key) throws Exception {
        Object value = in.get(key);
        if (!(value instanceof Long) && !(value instanceof Integer)) throw new IllegalArgumentException("CALENDAR_INTEGER_REQUIRED");
        return ((Number)value).longValue();
    }
    private static long id(JSONObject in,String key) throws Exception {
        long value=number(in,key); if(value<=0)throw new IllegalArgumentException("CALENDAR_ID_INVALID"); return value;
    }
    private static boolean bool(JSONObject in,String key,boolean fallback) throws Exception {
        if(!in.has(key))return fallback;
        if(!(in.get(key) instanceof Boolean))throw new IllegalArgumentException("CALENDAR_BOOLEAN_REQUIRED");
        return in.getBoolean(key);
    }
    static JSONArray calendars(Context context) throws Exception {
        JSONArray out = new JSONArray();
        String[] fields={Calendars._ID,Calendars.CALENDAR_DISPLAY_NAME,Calendars.ACCOUNT_NAME,Calendars.ACCOUNT_TYPE,
                Calendars.IS_PRIMARY,Calendars.CALENDAR_ACCESS_LEVEL,Calendars.VISIBLE,Calendars.SYNC_EVENTS,Calendars.OWNER_ACCOUNT};
        try(Cursor c=context.getContentResolver().query(Calendars.CONTENT_URI,fields,Calendars.DELETED+"=0",null,Calendars._ID+" ASC")) {
            if(c==null)throw new IllegalStateException("CALENDAR_UNAVAILABLE");
            while(c.moveToNext()) out.put(new JSONObject().put("id",c.getLong(0)).put("displayName",text(c,1,500))
                    .put("accountName",text(c,2,500)).put("accountType",text(c,3,200)).put("isPrimary",c.getInt(4)==1)
                    .put("writable",c.getInt(5)>=Calendars.CAL_ACCESS_CONTRIBUTOR).put("visible",c.getInt(6)==1)
                    .put("syncEvents",c.getInt(7)==1).put("ownerAccount",text(c,8,500)));
        }
        return out;
    }
    private static JSONObject choose(Context context,Long requested) throws Exception {
        JSONArray all=calendars(context); List<JSONObject> matches=new ArrayList<>();
        for(int i=0;i<all.length();i++) {
            JSONObject c=all.getJSONObject(i);
            var candidate=new DiningCalendarSelection.Calendar(c.getLong("id"),c.getString("displayName"),c.getString("accountName"),c.getString("ownerAccount"),c.getString("accountType"),c.getBoolean("isPrimary")?1:0,c.getBoolean("writable")?500:200,c.getBoolean("syncEvents")?1:0,0);
            if(requested!=null) {
                if(candidate.id()==requested && DiningCalendarSelection.writableSynced(candidate))matches.add(c);
            } else if(DiningCalendarSelection.eligible(candidate))matches.add(c);
        }
        if(matches.size()!=1)throw new IllegalArgumentException(matches.isEmpty()?"CALENDAR_WRITABLE_SYNCED_REQUIRED":"CALENDAR_SELECTION_AMBIGUOUS");
        return matches.get(0);
    }
    static List<Instance> rows(Context context,long start,long end,JSONObject in) throws Exception {
        CalendarLogic.window(start,end);
        String where=Events.DELETED+"=0 AND "+"("+Instances.STATUS+" IS NULL OR "+Instances.STATUS+"!=2)";
        List<String> args=new ArrayList<>(); JSONArray ids=in.optJSONArray("calendarIds");
        if(in.has("calendarIds")&&(ids==null||ids.length()==0||ids.length()>50))throw new IllegalArgumentException("CALENDAR_IDS_INVALID");
        if(ids!=null) {
            Set<Long> available=new HashSet<>(); JSONArray all=calendars(context);
            for(int i=0;i<all.length();i++)available.add(all.getJSONObject(i).getLong("id"));
            List<String> marks=new ArrayList<>();
            for(int i=0;i<ids.length();i++) {
                long cid=id(new JSONObject().put("id",ids.get(i)),"id");
                if(!available.contains(cid))throw new IllegalArgumentException("CALENDAR_ID_UNAVAILABLE");
                args.add(Long.toString(cid)); marks.add("?");
            }
            where+=" AND "+Instances.CALENDAR_ID+" IN ("+String.join(",",marks)+")";
        } else where+=" AND "+Instances.VISIBLE+"=1";
        Uri.Builder uri=Instances.CONTENT_URI.buildUpon(); ContentUris.appendId(uri,start); ContentUris.appendId(uri,end);
        String[] fields={Instances.EVENT_ID,Instances.BEGIN,Instances.END,Instances.ALL_DAY,Instances.SELF_ATTENDEE_STATUS,Instances.AVAILABILITY,Instances.TITLE,Instances.CALENDAR_ID};
        List<Instance> out=new ArrayList<>();
        try(Cursor c=context.getContentResolver().query(uri.build(),fields,where,args.toArray(new String[0]),Instances.BEGIN+" ASC, "+Instances.EVENT_ID+" ASC")) {
            if(c==null)throw new IllegalStateException("CALENDAR_UNAVAILABLE");
            while(c.moveToNext()) {
                if(out.size()>=MAX_INSTANCES)throw new IllegalArgumentException("CALENDAR_TOO_MANY_INSTANCES_NARROW_WINDOW");
                out.add(new Instance(c.getLong(7),new CalendarLogic.Busy(c.getLong(0),c.getLong(1),c.getLong(2),c.getInt(3)==1,
                        c.getInt(4)==Attendees.ATTENDEE_STATUS_DECLINED,c.getInt(5)==Events.AVAILABILITY_FREE,text(c,6,500))));
            }
        }
        return out;
    }
    private static JSONObject instances(Context context,JSONObject in) throws Exception {
        List<Instance> rows=rows(context,number(in,"windowStart"),number(in,"windowEnd"),in);
        long offset=in.has("offset")?number(in,"offset"):0, limit=in.has("limit")?number(in,"limit"):20;
        if(offset<0||offset>MAX_INSTANCES||limit<1||limit>50)throw new IllegalArgumentException("CALENDAR_PAGE_INVALID");
        JSONArray out=new JSONArray();
        for(int i=(int)offset;i<rows.size()&&out.length()<limit;i++) {
            CalendarLogic.Busy b=rows.get(i).busy;
            JSONObject e=event(context,b.eventId(),true);
            e.put("start",b.start()).put("end",b.end()).put("startIso",iso(b.start())).put("endIso",iso(b.end()));
            out.put(e);
        }
        return new JSONObject().put("instances",out).put("total",rows.size()).put("nextOffset",offset+out.length()<rows.size()?offset+out.length():JSONObject.NULL);
    }
    static JSONObject event(Context context,long id,boolean enrich) throws Exception {
        return event(context, id, enrich, false);
    }

    private static JSONObject event(Context context, long id, boolean enrich, boolean tolerateAttendeeErrors) throws Exception {
        try(Cursor c=context.getContentResolver().query(ContentUris.withAppendedId(Events.CONTENT_URI,id),EVENT_FIELDS,null,null,null)) {
            if(c==null||!c.moveToFirst()||c.getInt(13)!=0)throw new IllegalArgumentException("CALENDAR_EVENT_NOT_FOUND");
            JSONObject e=new JSONObject().put("eventId",c.getLong(0)).put("calendarId",c.getLong(1)).put("title",text(c,2,enrich?500:Integer.MAX_VALUE))
                    .put("start",c.getLong(3)).put("end",c.isNull(4)?JSONObject.NULL:c.getLong(4)).put("timezone",text(c,5,100))
                    .put("allDay",c.getInt(6)==1).put("location",text(c,7,enrich?2000:Integer.MAX_VALUE)).put("description",text(c,8,enrich?8000:Integer.MAX_VALUE))
                    .put("organizer",text(c,9,500)).put("selfAttendeeStatus",c.getInt(10))
                    .put("syncState",new JSONObject().put("dirty",c.getInt(11)!=0).put("hasSyncId",!c.isNull(12)&&!c.getString(12).isEmpty()))
                    .put("recurring",!c.isNull(14)&&!c.getString(14).isEmpty()||!c.isNull(15)&&!c.getString(15).isEmpty())
                    .put("availability",c.getInt(16)).put("startIso",iso(c.getLong(3)));
            if(!c.isNull(4))e.put("endIso",iso(c.getLong(4)));
            if(enrich) {
                JSONArray links=new JSONArray();
                // Parse the full source before clipping the displayed description.
                for(var link:CalendarLogic.links(c.getString(7),c.getString(8)))links.put(new JSONObject().put("provider",link.provider()).put("url",link.url()));
                e.put("meetingLinks", links);
                try {
                    e.put("attendees", attendees(context, id));
                } catch (Exception unavailable) {
                    if (!tolerateAttendeeErrors) throw unavailable;
                    e.put("attendeesUnavailable", true);
                }
                if(links.length()>0)e.put("meetingLink",links.getJSONObject(0).getString("url"));
            }
            return e;
        }
    }
    private static JSONArray attendees(Context context,long id) throws Exception {
        JSONArray out=new JSONArray();
        try(Cursor c=Attendees.query(context.getContentResolver(),id,new String[]{Attendees.ATTENDEE_NAME,Attendees.ATTENDEE_EMAIL,Attendees.ATTENDEE_STATUS})) {
            if(c==null)throw new IllegalStateException("CALENDAR_ATTENDEES_UNAVAILABLE");
            while(c.moveToNext()) {
                if(out.length()>=500)throw new IllegalArgumentException("CALENDAR_TOO_MANY_ATTENDEES");
                out.put(new JSONObject().put("name",text(c,0,200)).put("email",text(c,1,320)).put("status",c.getInt(2)));
            }
        }
        return out;
    }
    static String meetingLink(Context context, long id) throws Exception {
        try (Cursor row = context.getContentResolver().query(ContentUris.withAppendedId(Events.CONTENT_URI, id),
                new String[]{Events.EVENT_LOCATION, Events.DESCRIPTION}, Events.DELETED + "=0", null, null)) {
            if (row == null || !row.moveToFirst()) return "";
            var links = CalendarLogic.links(row.getString(0), row.getString(1));
            return links.isEmpty() ? "" : links.get(0).url();
        }
    }
    private static JSONObject approvalEvent(Context context, long id) throws Exception {
        try (Cursor row = context.getContentResolver().query(ContentUris.withAppendedId(Events.CONTENT_URI, id),
                new String[]{Events.TITLE, Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE, Events.DELETED},
                null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getInt(4) != 0)
                throw new IllegalArgumentException("CALENDAR_EVENT_NOT_FOUND");
            JSONObject details = new JSONObject().put("title", text(row, 0, 200))
                    .put("startIso", iso(row.getLong(1))).put("timezone", text(row, 3, 100));
            if (!row.isNull(2)) details.put("endIso", iso(row.getLong(2)));
            return details;
        }
    }
    static JSONObject conflictSummary(Context context,long start,long end,long exclude) throws Exception {
        List<CalendarLogic.Busy> busy=rows(context,start,end,new JSONObject()).stream().map(Instance::busy).toList();
        List<CalendarLogic.Busy> found=CalendarLogic.conflicts(busy,start,end,exclude,false);
        JSONArray titles=new JSONArray();for(var b:found)if(titles.length()<5)titles.put(b.title());
        return new JSONObject().put("conflictCount",found.size()).put("conflictTitles",titles);
    }
    private static JSONObject intervals(Context context,String method,JSONObject in) throws Exception {
        long start=number(in,"windowStart"),end=number(in,"windowEnd");
        List<CalendarLogic.Busy> busy;
        synchronized (CalendarStore.class) {
            busy = rows(context, start, end, in).stream().map(Instance::busy).toList();
        }
        boolean allDay=bool(in,"includeAllDay",false); JSONArray result=new JSONArray();
        if(method.equals("conflicts")) {
            long exclude=in.has("excludeEventId")?id(in,"excludeEventId"):-1;
            for(var b:CalendarLogic.conflicts(busy,start,end,exclude,allDay))result.put(new JSONObject().put("eventId",b.eventId()).put("title",b.title()).put("start",b.start()).put("end",b.end()));
            return new JSONObject().put("conflicts",result).put("conflictCount",result.length());
        }
        long duration=number(in,"durationMinutes");if(duration>527040||duration<1)throw new IllegalArgumentException("CALENDAR_DURATION_INVALID");
        List<CalendarLogic.Busy> combined = new ArrayList<>(busy);
        String scope = "on_device_calendars_only";
        JSONArray queriedEmails = new JSONArray();
        JSONObject emailErrors = new JSONObject();
        if (in.has("emails")) {
            List<String> emails = emails(in, "emails");
            if (!emails.isEmpty()) {
                String token = CalendarOAuthStore.validAccessToken(context, null);
                CalendarGoogleApi.FreeBusyResult fb = CalendarGoogleApi.queryFreeBusy(
                        token, start, end, emails, url -> (java.net.HttpURLConnection) url.openConnection());
                combined.addAll(fb.busy());
                for (String email : emails) queriedEmails.put(email);
                for (var entry : fb.errors().entrySet()) emailErrors.put(entry.getKey(), entry.getValue());
                scope = "on_device_and_google_freebusy";
            }
        }
        for(var s:CalendarLogic.free(combined,start,end,(int)duration,allDay))result.put(new JSONObject().put("start",s.start()).put("end",s.end()).put("startIso",iso(s.start())).put("endIso",iso(s.end())));
        JSONObject out = new JSONObject().put("freeSlots",result).put("scope",scope);
        if (queriedEmails.length() > 0) {
            out.put("queriedEmails", queriedEmails).put("emailErrors", emailErrors).put("incomplete", emailErrors.length() > 0);
        }
        return out;
    }
    private static List<String> emails(JSONObject in, String key) throws Exception {
        JSONArray raw = in.optJSONArray(key);
        if (raw == null || raw.length() > 20) throw new IllegalArgumentException("CALENDAR_EMAILS_INVALID");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            Object item = raw.get(i);
            if (!(item instanceof String)) throw new IllegalArgumentException("CALENDAR_EMAIL_INVALID");
            String clean = CalendarLogic.email((String) item);
            if (!out.contains(clean)) out.add(clean);
        }
        return out;
    }
    private record LocalRsvp(JSONObject result, JSONObject calendar, String ownerEmail, String syncId, String response) {}

    private static JSONObject respond(Context context, JSONObject in) throws Exception {
        LocalRsvp local = respondLocal(context, in);
        JSONObject result = local.result.put("cloudVerified", false);
        if (!local.syncId.isEmpty()) {
            try {
                String token = CalendarOAuthStore.validAccessToken(context, local.ownerEmail);
                if (token != null) {
                    CalendarGoogleApi.CloudRsvpResult cloud = CalendarGoogleApi.patchRsvp(
                            token, "primary", local.syncId, local.ownerEmail, local.response,
                            url -> (java.net.HttpURLConnection) url.openConnection());
                    result.put("cloudVerified", cloud.updated());
                }
            } catch (CalendarGoogleApi.ApiError error) {
                result.put("cloudError", error.getMessage());
            } catch (Exception unavailable) {
                result.put("cloudError", "CALENDAR_CLOUD_RSVP_UNAVAILABLE");
            }
        }
        return result.put("syncRequested", !result.getBoolean("cloudVerified") && sync(local.calendar));
    }

    private static synchronized LocalRsvp respondLocal(Context context, JSONObject in) throws Exception {
        long eventId = id(in, "eventId");
        String response = CalendarLogic.rsvpResponse(in.optString("response", null));
        int statusCode = switch (response) {
            case "accepted" -> Attendees.ATTENDEE_STATUS_ACCEPTED;
            case "declined" -> Attendees.ATTENDEE_STATUS_DECLINED;
            default -> Attendees.ATTENDEE_STATUS_TENTATIVE;
        };
        JSONObject before = event(context, eventId, false);
        if (before.getBoolean("recurring")) throw new IllegalArgumentException("CALENDAR_RECURRING_EDIT_REQUIRES_SERIES_POLICY");
        JSONObject calendar = choose(context, before.getLong("calendarId"));
        String owner = localRsvpOwner(calendar.getString("accountName"), calendar.getString("ownerAccount"),
                before.getString("organizer"));
        ContentResolver resolver = context.getContentResolver();
        String syncId = "";
        try (Cursor c = resolver.query(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), new String[]{Events._SYNC_ID}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) syncId = c.getString(0);
        }
        long attendeeRowId;
        try (Cursor c = Attendees.query(resolver, eventId, new String[]{Attendees._ID, Attendees.ATTENDEE_EMAIL, Attendees.ATTENDEE_RELATIONSHIP})) {
            attendeeRowId = localRsvpAttendee(c, owner);
        }
        ContentValues status = new ContentValues();
        status.put(Attendees.ATTENDEE_STATUS, statusCode);
        String selection = Attendees._ID + "=? AND " + Attendees.EVENT_ID + "=? AND "
                + Attendees.ATTENDEE_EMAIL + "=? AND " + Attendees.ATTENDEE_RELATIONSHIP + "=?";
        String[] args = {Long.toString(attendeeRowId), Long.toString(eventId), owner,
                Integer.toString(Attendees.RELATIONSHIP_ATTENDEE)};
        if (resolver.update(Attendees.CONTENT_URI, status, selection, args) != 1)
            throw new IllegalStateException("CALENDAR_RSVP_REJECTED");
        JSONObject after = event(context, eventId, true, true);
        if (after.getInt("selfAttendeeStatus") != statusCode) throw new IllegalStateException("CALENDAR_READBACK_FAILED");
        JSONObject result = new JSONObject().put("event", after).put("response", response).put("verified", true);
        return new LocalRsvp(result, calendar, CalendarLogic.email(owner), syncId, response);
    }

    static String localRsvpOwner(String accountName, String ownerAccount, String organizer) {
        String account = CalendarLogic.email(accountName);
        if (!account.equalsIgnoreCase(ownerAccount) || account.equalsIgnoreCase(organizer.trim()))
            throw new IllegalArgumentException("CALENDAR_RSVP_NOT_INVITED");
        return ownerAccount;
    }

    static long localRsvpAttendee(Cursor attendees, String ownerAccount) {
        if (attendees == null) throw new IllegalStateException("CALENDAR_ATTENDEES_UNAVAILABLE");
        long rowId = -1;
        while (attendees.moveToNext()) {
            // The Android calendar provider mirrors self status using the exact owner address.
            if (!ownerAccount.equals(attendees.getString(1))) continue;
            if (rowId >= 0 || attendees.getInt(2) != Attendees.RELATIONSHIP_ATTENDEE)
                throw new IllegalArgumentException("CALENDAR_RSVP_NOT_INVITED");
            rowId = attendees.getLong(0);
        }
        if (rowId < 0) throw new IllegalArgumentException("CALENDAR_RSVP_NOT_INVITED");
        return rowId;
    }
    private static JSONObject mutate(Context context,String method,JSONObject in) throws Exception {
        if(method.equals("update")&&in.length()==1)throw new IllegalArgumentException("CALENDAR_UPDATE_EMPTY");
        ContentResolver resolver=context.getContentResolver(); long eventId=-1; JSONObject before=null;
        if(!method.equals("create")) { eventId=id(in,"eventId"); before=event(context,eventId,false); }
        Long selected = before != null ? Long.valueOf(before.getLong("calendarId"))
                : in.has("calendarId") ? Long.valueOf(id(in,"calendarId")) : null;
        JSONObject calendar=choose(context,selected);
        if(before!=null&&before.getBoolean("recurring"))throw new IllegalArgumentException("CALENDAR_RECURRING_EDIT_REQUIRES_SERIES_POLICY");
        Uri target=eventId>0?ContentUris.withAppendedId(Events.CONTENT_URI,eventId):null;
        if(method.equals("delete")) {
            if(resolver.delete(Events.CONTENT_URI,Events._ID+"=? AND "+Events.DELETED+"=0",new String[]{Long.toString(eventId)})!=1)throw new IllegalStateException("CALENDAR_DELETE_REJECTED");
            try(Cursor c=resolver.query(target,new String[]{Events.DELETED},null,null,null)) {
                if(c==null)throw new IllegalStateException("CALENDAR_READBACK_FAILED");
                if(c.moveToFirst()&&c.getInt(0)==0)throw new IllegalStateException("CALENDAR_READBACK_FAILED");
            }
            return new JSONObject().put("eventId",eventId).put("deleted",true).put("verified",true).put("syncRequested",sync(calendar));
        }
        JSONObject changes = mutationFields(in, before);
        ContentValues values = new ContentValues();
        if (changes.has("title")) values.put(Events.TITLE, changes.getString("title"));
        if (changes.has("start")) values.put(Events.DTSTART, changes.getLong("start"));
        if (changes.has("end")) values.put(Events.DTEND, changes.getLong("end"));
        if (changes.has("timezone")) {
            values.put(Events.EVENT_TIMEZONE, changes.getString("timezone"));
            values.put(Events.EVENT_END_TIMEZONE, changes.getString("timezone"));
        }
        if (changes.has("allDay")) values.put(Events.ALL_DAY, changes.getBoolean("allDay") ? 1 : 0);
        if (changes.has("location")) values.put(Events.EVENT_LOCATION, changes.getString("location"));
        if (changes.has("description")) values.put(Events.DESCRIPTION, changes.getString("description"));
        long start = changes.has("start") ? changes.getLong("start") : before.optLong("start");
        long end = changes.has("end") ? changes.getLong("end") : before.optLong("end");
        JSONObject conflicts = editConflicts(context, start, end, eventId);
        if (before == null) {
            values.put(Events.CALENDAR_ID, calendar.getLong("id"));
            eventId = createEvent(resolver, values, in.has("attendees") ? emails(in, "attendees") : List.of());
        } else if (resolver.update(Events.CONTENT_URI, values, Events._ID+"=? AND "+Events.DELETED+"=0",
                new String[]{Long.toString(eventId)}) != 1) {
            throw new IllegalStateException("CALENDAR_UPDATE_REJECTED");
        }
        JSONObject after = event(context, eventId, true, true);
        for (Iterator<String> keys = changes.keys(); keys.hasNext();) {
            String key = keys.next();
            if (!String.valueOf(changes.get(key)).equals(String.valueOf(after.get(key))))
                throw new IllegalStateException("CALENDAR_READBACK_FAILED");
        }
        return new JSONObject().put("event",after).put("verified",true).put("conflicts",conflicts).put("syncRequested",sync(calendar));
    }

    static JSONObject mutationFields(JSONObject in, JSONObject before) throws Exception {
        boolean creating = before == null;
        JSONObject changes = new JSONObject();
        if (creating || in.has("title")) changes.put("title", string(in, "title", 500, true));
        if (creating || in.has("start")) changes.put("start", number(in, "start"));
        if (creating || in.has("end")) changes.put("end", number(in, "end"));
        if (creating || in.has("timezone")) {
            String zone = string(in, "timezone", 100, true);
            CalendarLogic.timezone(zone);
            changes.put("timezone", zone);
        }
        if (creating || in.has("allDay")) changes.put("allDay", bool(in, "allDay", false));
        if (creating || in.has("location")) changes.put("location", in.has("location") ? string(in, "location", 2000, false) : "");
        if (creating || in.has("description")) changes.put("description", in.has("description") ? string(in, "description", 8000, false) : "");
        if (changes.has("start") || changes.has("end") || changes.has("timezone") || changes.has("allDay")) {
            long start = changes.has("start") ? changes.getLong("start") : number(before, "start");
            long end = changes.has("end") ? changes.getLong("end") : number(before, "end");
            boolean allDay = changes.has("allDay") ? changes.getBoolean("allDay") : before.getBoolean("allDay");
            String zone = changes.has("timezone") ? changes.getString("timezone") : before.getString("timezone");
            CalendarLogic.window(start, end);
            CalendarLogic.allDay(start, end, zone, allDay);
        }
        return changes;
    }

    private static JSONObject editConflicts(Context context, long start, long end, long eventId) throws Exception {
        try {
            CalendarLogic.window(start, end);
        } catch (IllegalArgumentException invalidExistingTimes) {
            return new JSONObject().put("unavailable", true).put("conflictCount", 0).put("conflictTitles", new JSONArray());
        }
        return conflictSummary(context, start, end, eventId);
    }

    private static long createEvent(ContentResolver resolver, ContentValues values, List<String> invited) throws Exception {
        ArrayList<ContentProviderOperation> operations = new ArrayList<>();
        operations.add(ContentProviderOperation.newInsert(Events.CONTENT_URI).withValues(values).build());
        for (String guest : invited) {
            operations.add(ContentProviderOperation.newInsert(Attendees.CONTENT_URI)
                    .withValueBackReference(Attendees.EVENT_ID, 0)
                    .withValue(Attendees.ATTENDEE_EMAIL, guest)
                    .withValue(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
                    .withValue(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
                    .withValue(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_INVITED)
                    .build());
        }
        try {
            return ContentUris.parseId(resolver.applyBatch(CalendarContract.AUTHORITY, operations)[0].uri);
        } catch (OperationApplicationException rejected) {
            throw new IllegalStateException("CALENDAR_CREATE_REJECTED", rejected);
        }
    }
    private static boolean sync(JSONObject calendar) {
        try {
            Bundle extras=new Bundle();extras.putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL,true);extras.putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED,true);
            ContentResolver.requestSync(new Account(calendar.getString("accountName"),calendar.getString("accountType")),CalendarContract.AUTHORITY,extras);return true;
        } catch(Exception unavailable) { return false; }
    }
    private static String string(JSONObject in,String key,int max,boolean required) throws Exception {
        if(!(in.get(key) instanceof String))throw new IllegalArgumentException("CALENDAR_STRING_REQUIRED");
        return CalendarLogic.text(in.getString(key),max,required);
    }
    private static String text(Cursor c,int index,int max) {String s=c.isNull(index)?"":c.getString(index);return s.length()>max?s.substring(0,max):s;}
    private static String iso(long time) { return Instant.ofEpochMilli(time).toString(); }
    private CalendarStore() {}
}
