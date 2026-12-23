package org.agentos.lab;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Clock operations stay on device; deleting an alarm always needs native approval. */
final class ClockBridge {
    private static final Set<String> READS = Set.of("list_alarms", "get_alarm", "next_alarm");
    private static final List<String> FIELDS = List.of("hour", "minutes", "label", "days", "vibrate", "enabled");
    private static final Map<String, String> METHODS = Map.of("list_alarms", "alarms/list", "get_alarm", "alarms/get",
            "next_alarm", "alarms/next", "create_alarm", "alarms/create", "update_alarm", "alarms/update",
            "toggle_alarm", "alarms/toggle", "delete_alarm", "alarms/delete", "set_timer", "timer/set", "dismiss_timer", "timer/dismiss");

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && args.optString("action").equals("delete_alarm"); }

    static String approvalReason(JSONObject args) {
        return switch (args == null ? "" : args.optString("action")) {
            case "create_alarm" -> "Allow creating this alarm?";
            case "update_alarm" -> "Allow changing this alarm?";
            case "toggle_alarm" -> "Allow enabling or disabling this alarm?";
            case "delete_alarm" -> "Allow deleting this alarm?";
            case "set_timer" -> "Allow starting this timer?";
            case "dismiss_timer" -> "Allow requesting dismissal of the current timer?";
            default -> "Allow this clock operation?";
        };
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception {
        String action = args.optString("action");
        if (!METHODS.containsKey(action) || READS.contains(action)) throw new IOException("CLOCK_ACTION_UNSUPPORTED");
        JSONArray details = new JSONArray();
        if (Set.of("update_alarm", "toggle_alarm", "delete_alarm").contains(action)) {
            Object id = args.opt("alarmId");
            if (!(id instanceof Integer || id instanceof Long) || ((Number) id).longValue() <= 0) throw new IOException("INVALID_ALARM_ID");
            JSONObject current = callProvider("alarms/get", new JSONObject().put("alarmId", id));
            JSONObject shown = new JSONObject();
            for (String field : new String[]{"alarmId", "time", "days", "label", "enabled", "vibrate"}) shown.put(field, current.get(field));
            append(details, "Current alarm: " + shown);
        }
        if (action.equals("delete_alarm")) append(details, "Delete this alarm and cancel its scheduled trigger.");
        else if (action.equals("dismiss_timer")) append(details, "Ask DeskClock to dismiss the current timer. Stock DeskClock does not expose an active timer list; this request does not verify dismissal.");
        else {
            JSONObject proposed = new JSONObject();
            List<String> fields = action.equals("set_timer") ? List.of("durationSeconds", "label")
                    : action.equals("toggle_alarm") ? List.of("enabled") : FIELDS;
            for (String field : fields) if (args.has(field)) proposed.put(field, args.get(field));
            if (proposed.length() == 0) throw new IOException("INVALID_ARGUMENT");
            append(details, "Proposed " + action + ": " + proposed);
        }
        return details;
    }

    private static void append(JSONArray details, String value) throws IOException {
        // JSON escapes line breaks; also escape bidi controls in existing GUI-created labels.
        StringBuilder escaped = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.getType(c) == Character.FORMAT) escaped.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else escaped.append(c);
        }
        for (int start = 0; start < escaped.length();) {
            if (details.length() >= OffDevicePolicy.DETAILS) throw new IOException("TOO_LARGE_TO_CONFIRM");
            int end = Math.min(escaped.length(), start + 1900);
            if (end < escaped.length() && Character.isHighSurrogate(escaped.charAt(end - 1)) && Character.isLowSurrogate(escaped.charAt(end))) end--;
            details.put(escaped.substring(start, end)); start = end;
        }
    }

    static JSONObject control(JSONObject input) throws Exception {
        if (input == null) throw new IOException("CLOCK_ACTION_UNSUPPORTED");
        JSONObject args = new JSONObject(input.toString());
        String method = METHODS.get(args.optString("action"));
        if (method == null) throw new IOException("CLOCK_ACTION_UNSUPPORTED");
        args.remove("action"); return callProvider(method, args);
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(PhoneAppCatalog.currentUser()),
                "--uri", "content://org.agentos.assistant.clock", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("CLOCK_SOURCE_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "CLOCK_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"list_alarms", "get_alarm", "next_alarm",
                        "create_alarm", "update_alarm", "toggle_alarm", "delete_alarm", "set_timer", "dismiss_timer"})))
                .put("alarmId", new JSONObject().put("type", "integer").put("minimum", 1))
                .put("enabledOnly", new JSONObject().put("type", "boolean").put("default", false))
                .put("query", PhoneNativeTools.string(256))
                .put("hour", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
                .put("minutes", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 59))
                .put("label", PhoneNativeTools.string(200))
                .put("days", new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string")
                        .put("description", "Case-insensitive mon, tue, wed, thu, fri, sat, sun; duplicates are removed. Empty means one-shot.")))
                .put("vibrate", new JSONObject().put("type", "boolean"))
                .put("enabled", new JSONObject().put("type", "boolean"))
                .put("durationSeconds", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 86400));
        return new JSONObject().put("type", "function").put("name", "clock")
                .put("description", "Read and manage real DeskClock alarms and start timers. ALWAYS use this tool or CLI for checking, creating, editing, toggling, deleting alarms and setting timers; NEVER open the Clock UI to scroll/tap. list_alarms optionally filters enabledOnly (default false) and case-insensitive query across label/HH:mm; sorts enabled first, time then alarmId. Returns items,total,enabledCount (within filtered results), nextAlarm and timezone. get_alarm needs alarmId; next_alarm reads AlarmManager's nextAlarm (null if none), with matching DeskClock metadata when available. create_alarm requires hour 0..23 and minutes 0..59; defaults label empty, days [], vibrate true, enabled true. days are case-insensitive mon/tue/wed/thu/fri/sat/sun, deduplicated. Labels are 0..200 characters without control/bidi characters. update_alarm needs alarmId and at least one of hour/minutes/label/days/vibrate/enabled; omitted fields are retained. toggle_alarm needs alarmId and boolean enabled. Enabled alarms are verified against both the GUI store and active trigger instances; updates can replace alarmId and return previousAlarmId. Always use the returned ID. delete_alarm needs alarmId and ALWAYS asks native approval with current time/days/label, even in full mode. Other writes ask in ask mode. Every write is blocked in read-only conversations; do not call confirm_action separately. set_timer requires durationSeconds 1..86400, optional label; starts via ACTION_SET_TIMER. dismiss_timer requests ACTION_DISMISS_TIMER; dismissal is not verified and DeskClock may display its selection UI. Stock DeskClock exposes no active timer list; never fabricate one. Scheduling timeouts may leave partial changes: re-read before retrying. Permission failures are errors, never empty results.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }

    private ClockBridge() {}
}
