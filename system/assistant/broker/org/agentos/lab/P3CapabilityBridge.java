package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Current-user transport and strict request shape shared by the P3 native utilities. */
final class P3CapabilityBridge {
    static JSONObject payload(JSONObject input, String family, Set<String> actions, Set<String> fields) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !actions.contains(action))
            throw new IOException(family.toUpperCase(java.util.Locale.ROOT) + "_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        JSONObject result = new JSONObject();
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next(); if (key.equals("action")) continue;
            if (!fields.contains(key)) throw new IOException("INVALID_ARGUMENT");
            result.put(key, input.get(key));
        }
        return result;
    }
    static String option(JSONObject input, String key, String fallback, Set<String> choices, String error) throws IOException {
        Object value = input.has(key) ? input.opt(key) : fallback;
        if (!(value instanceof String text) || !choices.contains(text)) throw new IOException(error);
        return text;
    }
    static JSONObject call(String family, String method, JSONObject args) throws Exception {
        int user = PhoneAppCatalog.currentUser();
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(user),
                "--uri", "content://org.agentos.assistant." + family, "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        String prefix = family.toUpperCase(java.util.Locale.ROOT);
        if (envelope == null) throw new IOException(prefix + "_SOURCE_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", prefix + "_PROVIDER_ERROR"));
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        return envelope.getJSONObject("result");
    }
    static JSONObject enumeration(String... values) throws Exception { return new JSONObject().put("type", "string").put("enum", new JSONArray(values)); }
    static JSONObject definition(String name, String description, JSONObject fields) throws Exception {
        return new JSONObject().put("type", "function").put("name", name).put("description", description)
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private P3CapabilityBridge() {}
}
