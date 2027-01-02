package org.agentos.lab;

import org.json.JSONObject;

/** The Weather app at the far end of the production dispatch: it answers the provider calls and counts what leaves the phone. */
final class MemoryBridge {
    static int fetched;
    static String lastMethod = "";
    static JSONObject lastInput;

    static synchronized String command(String... args) throws Exception {
        if (!args[0].equals("/system/bin/content") || !args[5].equals("content://org.taku.weather.data")) throw new AssertionError("Unexpected device command");
        if (NativeBridge.lockHeld()) throw new AssertionError("A provider call held the bridge lock");
        if (args[7].equals("get")) return answer(new JSONObject().put("city", "Guangzhou").put("latitude", 23.1291).put("longitude", 113.2644).put("locationVersion", 3L));
        fetched++;
        lastMethod = args[7];
        lastInput = new JSONObject(args[9]);
        return answer(new JSONObject().put("command", args[7]));
    }

    private static String answer(JSONObject result) throws Exception { return new JSONObject().put("ok", true).put("result", result).toString(); }

    static JSONObject contentResult(String output) { try { return new JSONObject(output); } catch (Exception impossible) { return null; } }
}
