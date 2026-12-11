package org.agentos.lab;

import java.io.IOException;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import org.json.*;

/** Composable calendar operations with approval for calendar writes and Google FreeBusy. */
final class CalendarBridge {
    static boolean observation(JSONObject args) {
        return args != null && !externalFreeBusy(args)
                && Set.of("calendars", "instances", "get", "conflicts", "find_free_slots", "oauth_status").contains(args.optString("action"));
    }
    static boolean externalFreeBusy(JSONObject args) {
        return args != null && "find_free_slots".equals(args.optString("action")) && args.has("emails");
    }
    static boolean requiresApproval(JSONObject args) {
        return args != null && (externalFreeBusy(args)
                || Set.of("create", "update", "delete", "respond").contains(args.optString("action")));
    }
    static String approvalReason(JSONObject args) {
        return switch (args.optString("action")) {
            case "find_free_slots" -> "Allow sending these email addresses to Google Calendar to check availability?";
            case "create" -> "Allow creating this calendar event?";
            case "update" -> "Allow updating calendar event #" + args.optLong("eventId") + "?";
            case "delete" -> "Allow deleting calendar event #" + args.optLong("eventId") + "?";
            case "respond" -> "Allow sending this RSVP for calendar event #" + args.optLong("eventId") + "?";
            default -> "Allow this calendar operation?";
        };
    }
    static JSONArray approvalDetails(JSONObject args) throws Exception {
        JSONArray details = new JSONArray();
        String action = args.optString("action");
        if (Set.of("update", "delete", "respond").contains(action)) {
            Object value = args.opt("eventId");
            if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() <= 0)
                throw new IOException("CALENDAR_ID_INVALID");
            JSONObject event;
            try {
                event = callProvider("approval_event", new JSONObject().put("eventId", value)).getJSONObject("result");
            } catch (IOException error) {
                throw error;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("CALENDAR_PROVIDER_UNAVAILABLE", interrupted);
            } catch (Exception error) {
                throw new IOException("CALENDAR_PROVIDER_UNAVAILABLE", error);
            }
            StringJoiner current = new StringJoiner("\n");
            current.add("Current event: " + approvalText(event.optString("title"), 200));
            current.add("Start (UTC): " + event.getString("startIso"));
            if (event.has("endIso")) current.add("End (UTC): " + event.getString("endIso"));
            if (!event.optString("timezone").isBlank()) current.add("Event timezone: " + approvalText(event.getString("timezone"), 100));
            details.put(current.toString());
        }
        switch (action) {
            case "find_free_slots" -> appendAddresses(details, args.optJSONArray("emails"));
            case "respond" -> {
                String response = args.optString("response").trim().toLowerCase(Locale.ROOT);
                if (!Set.of("accepted", "declined", "tentative").contains(response)) throw new IOException("CALENDAR_RSVP_INVALID");
                details.put("Response: " + response);
            }
            case "create", "update" -> {
                StringJoiner fields = new StringJoiner("\n");
                if (args.has("title")) fields.add("Event: " + approvalText(args.optString("title"), 500));
                if (args.has("calendarId")) fields.add("Calendar #" + args.optLong("calendarId"));
                if (args.has("start")) fields.add("Start (UTC): " + Instant.ofEpochMilli(args.optLong("start")));
                if (args.has("end")) fields.add("End (UTC): " + Instant.ofEpochMilli(args.optLong("end")));
                if (args.has("timezone")) fields.add("Event timezone: " + approvalText(args.optString("timezone"), 100));
                if (args.has("allDay")) fields.add("All day: " + args.optBoolean("allDay"));
                if (args.has("location")) fields.add("Location: " + approvalText(args.optString("location"), 500));
                if (fields.length() > 0) details.put(fields.toString());
                if (args.has("description")) details.put("Description: " + approvalText(args.optString("description"), 480));
                if (args.has("attendees")) {
                    details.put("Invite these attendees:");
                    appendAddresses(details, args.optJSONArray("attendees"));
                }
            }
        }
        return details;
    }

    private static String approvalText(String value, int max) {
        String singleLine = value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
        return singleLine.length() > max ? singleLine.substring(0, max - 1) + "…" : singleLine;
    }

    private static void appendAddresses(JSONArray details, JSONArray emails) throws Exception {
        if (emails == null || emails.length() < 1 || emails.length() > 20) throw new IOException("CALENDAR_EMAILS_INVALID");
        StringJoiner group = new StringJoiner("\n");
        for (int i = 0; i < emails.length(); i++) {
            if (!(emails.get(i) instanceof String email) || email.length() > 320
                    || !email.trim().matches("[A-Za-z0-9._%+@-]+")) throw new IOException("CALENDAR_EMAIL_INVALID");
            group.add(email.trim().toLowerCase(Locale.ROOT));
            if ((i + 1) % 5 == 0 || i + 1 == emails.length()) {
                details.put(group.toString());
                group = new StringJoiner("\n");
            }
        }
    }
    static JSONObject control(JSONObject input) throws Exception {
        JSONObject args=new JSONObject(input.toString()); String action=args.getString("action");args.remove("action");
        if(!Set.of("calendars","instances","get","conflicts","find_free_slots","create","update","delete","respond","oauth_status").contains(action))
            throw new IOException("CALENDAR_ACTION_UNSUPPORTED");
        JSONObject envelope = callProvider(action, args);
        if (envelope.optBoolean("pending")) {
            JSONObject status = new JSONObject().put("jobId", envelope.getString("jobId"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            long delayMs = 250;
            do {
                if (deadline - System.nanoTime() <= 0) throw new IOException("CALENDAR_JOB_TIMEOUT");
                Thread.sleep(delayMs);
                envelope = callProvider("job_status", status);
                delayMs = 1000;
            } while (envelope.optBoolean("pending"));
        }
        return envelope.getJSONObject("result");
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", "0", "--uri",
                "content://org.agentos.assistant.calendar", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("CALENDAR_PROVIDER_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "CALENDAR_PROVIDER_ERROR"));
        return envelope;
    }
    static JSONObject definition() throws Exception {
        JSONObject fields=new JSONObject().put("action",new JSONObject().put("type","string").put("enum",new JSONArray(new String[]{"calendars","instances","get","conflicts","find_free_slots","create","update","delete","respond","oauth_status"})));
        for(String field:new String[]{"eventId","calendarId","start","end","windowStart","windowEnd","excludeEventId","durationMinutes","offset","limit"})
            fields.put(field,new JSONObject().put("type","integer").put("minimum",field.equals("offset")?0:1));
        fields.put("calendarIds",new JSONObject().put("type","array").put("minItems",1).put("maxItems",50).put("items",new JSONObject().put("type","integer").put("minimum",1)));
        fields.put("emails",new JSONObject().put("type","array").put("minItems",1).put("maxItems",20).put("items",PhoneNativeTools.string(320)));
        fields.put("attendees",new JSONObject().put("type","array").put("minItems",1).put("maxItems",20).put("items",PhoneNativeTools.string(320)));
        fields.put("response",new JSONObject().put("type","string").put("enum",new JSONArray(new String[]{"accepted","declined","tentative"})));
        fields.put("title",PhoneNativeTools.string(500)).put("timezone",PhoneNativeTools.string(100));
        fields.put("location",new JSONObject().put("type","string").put("maxLength",2000)).put("description",new JSONObject().put("type","string").put("maxLength",8000));
        for(String f:new String[]{"allDay","includeAllDay"})fields.put(f,new JSONObject().put("type","boolean"));
        return new JSONObject().put("type","function").put("name","calendar")
            .put("description","Read or change real on-device calendars and optional Google Calendar API FreeBusy/RSVP. calendars lists accounts and write eligibility; oauth_status checks Google Calendar API authorization. instances requires windowStart/windowEnd epoch milliseconds (max 366 days), optional calendarIds, offset/limit (max 50), and returns enriched attendees, meeting links and sync state. get requires eventId. conflicts uses windowStart/windowEnd, optional excludeEventId; returns busy instances overlapping that candidate/window. find_free_slots requires durationMinutes and returns maximal free intervals across selected on-device calendars; pass optional emails (max 20) to merge external Google Calendar FreeBusy when OAuth is authorized (reports emailErrors/incomplete if any calendar is inaccessible; fails with CALENDAR_OAUTH_REQUIRED if OAuth is unavailable). Sending emails to Google requires one-time user approval and is blocked in read-only conversations. create requires title,start,end,timezone, optional calendarId and optional attendees (max 20 emails). update requires exact eventId and changed fields; delete requires exact eventId. respond requires exact eventId and response (accepted/declined/tentative), updating the owner's attendee response and using verified Google OAuth for a conditional cloud update or requesting Android calendar sync. Recurring-series edits are refused. All-day writes require UTC midnight boundaries. Check conflicts and obtain confirm_action before writes, invitations, or RSVPs.")
            .put("inputSchema",new JSONObject().put("type","object").put("properties",fields).put("required",new JSONArray().put("action")).put("additionalProperties",false));
    }
    private CalendarBridge() {}
}
