package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

/** Actual agent schema, routing and ticket polling with the shell boundary replaced. */
public final class ActivityHistoryBridgeTest {
    private static void check(boolean pass) { if (!pass) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        JSONObject schema = ActivityHistoryBridge.usageDefinition().getJSONObject("inputSchema");
        check(schema.getJSONArray("required").toList().equals(Arrays.asList("from", "to")));
        check(schema.getJSONObject("properties").getJSONObject("limit").getInt("maximum") == 50);
        JSONObject request = new JSONObject().put("packageName", "com.example.app").put("from", 1).put("to", 2);
        check(ActivityHistoryBridge.usage(request).getBoolean("legacy"));
        check(ActivityHistoryBridge.usage(request.put("action", "summary")).getBoolean("legacy"));
        check(MemoryBridge.methods.isEmpty());
        try { ActivityHistoryBridge.usage(request.put("action", "other")); throw new AssertionError(); }
        catch (IllegalArgumentException e) { check(e.getMessage().equals("INVALID_USAGE_ACTION")); }

        request.remove("packageName");
        request.put("action", "sessions");
        MemoryBridge.reply(new JSONObject().put("pending",true).put("operationId","test"));
        MemoryBridge.reply(new JSONObject().put("items", new JSONArray()).put("total",0));
        check(ActivityHistoryBridge.usage(request).getInt("total") == 0);
        check(request.has("action") && !MemoryBridge.inputs.remove().has("action"));
        check(MemoryBridge.inputs.remove().getString("operationId").equals("test"));
        check(MemoryBridge.methods.remove().equals("sessions"));
        check(MemoryBridge.methods.remove().equals("operation/status"));

        check(ActivityHistoryBridge.visitDefinition().getString("name").equals("location_history"));
        check(OffDevicePolicy.contained("taku_phone.location_history"));
        JSONObject delete = new JSONObject().put("action","delete").put("confirm",true).put("all",true);
        try { ActivityHistoryBridge.visits(delete,false); throw new AssertionError(); }
        catch (IOException denied) { check(denied.getMessage().equals("CONFIRMATION_REQUIRED")); }
        check(MemoryBridge.methods.isEmpty());
        MemoryBridge.reply(new JSONObject().put("enabled",false));
        check(!ActivityHistoryBridge.visits(new JSONObject().put("action","status"),false).getBoolean("enabled"));
        check(MemoryBridge.methods.remove().equals("visits/status") && MemoryBridge.inputs.remove().length()==0);
        JSONObject history = ActivityHistoryBridge.definition();
        check(history.getString("name").equals("activity_history"));
        check(history.getJSONObject("inputSchema").getJSONArray("required").length() == 0);
        check(OffDevicePolicy.contained("taku_phone.activity_history") && !OffDevicePolicy.contained("activity_history_fake"));
        MemoryBridge.reply(new JSONObject().put("partial", true));
        check(ActivityHistoryBridge.history(new JSONObject().put("preset","today")).getBoolean("partial"));
        check(MemoryBridge.methods.remove().equals("list"));
        check(MemoryBridge.inputs.remove().getString("preset").equals("today"));
        MemoryBridge.results.add(new JSONObject().put("ok",false).put("code","APP_NOT_ALLOWED"));
        try { ActivityHistoryBridge.usage(request); throw new AssertionError(); }
        catch (IOException expected) { check(expected.getMessage().equals("APP_NOT_ALLOWED")); }
        MemoryBridge.reply(new JSONObject());
        MemoryBridge.changeUser = true;
        try { ActivityHistoryBridge.usage(request); throw new AssertionError(); }
        catch (IOException expected) { check(expected.getMessage().equals("ANDROID_USER_CHANGED")); }
        System.out.println("ActivityHistoryBridgeTest passed");
    }
}

final class AppUsageReader {
    static JSONObject read(JSONObject args) { return new JSONObject().put("legacy", args.has("packageName")); }
}

final class MemoryBridge {
    static final ArrayDeque<String> methods = new ArrayDeque<>();
    static final ArrayDeque<JSONObject> inputs = new ArrayDeque<>(), results = new ArrayDeque<>();
    static boolean changeUser;
    static String command(String... args) {
        if (!args[3].equals("10") || !args[5].equals(args[7].startsWith("visits/") ? "content://org.agentos.environment.arrival" : "content://org.agentos.assistant.activity-history"))
            throw new AssertionError(Arrays.toString(args));
        methods.add(args[7]);
        inputs.add(new JSONObject(args[9]));
        if (changeUser) PhoneAppCatalog.user++;
        return "ok";
    }
    static JSONObject contentResult(String output) { return results.remove(); }
    static void reply(JSONObject data) { results.add(new JSONObject().put("ok", true).put("result", data)); }
}

final class PhoneAppCatalog {
    static int user = 10;
    static int currentUser() { return user; }
}

final class NativeBridge {
    static boolean matchesTool(String tool, String name) { return tool.equals(name) || tool.equals("taku_phone." + name); }
}

final class PhoneNativeTools {
    static JSONObject string(int max) { return new JSONObject().put("type","string").put("maxLength",max); }
    static JSONObject tool(String name, String description, JSONObject properties, String... required) {
        return new JSONObject().put("name",name).put("inputSchema",new JSONObject()
                .put("properties", properties).put("required", new JSONArray(Arrays.asList(required))));
    }
}
