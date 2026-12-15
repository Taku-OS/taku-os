package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

/** Keeps supplied mail text out of conversation views while the app-server owns the original call. */
public final class MailArgumentPrivacy {
    private MailArgumentPrivacy() {}

    public static boolean hidesArguments(JSONObject item) {
        if (!"dynamicToolCall".equals(item.optString("type"))) return false;
        String tool = item.optString("tool");
        String namespace = item.optString("namespace");
        if ("mail".equals(tool)) return namespace.isEmpty() || "taku_phone".equals(namespace);
        if (!"taku_phone".equals(namespace) && !tool.startsWith("taku_phone")) return false;
        String name = tool.substring(Math.max(tool.lastIndexOf('.'), tool.lastIndexOf('/')) + 1);
        return "mail".equals(name) || "taku_phone__mail".equals(name);
    }

    public static void scrubTurn(JSONObject turn) {
        JSONArray items = turn.optJSONArray("items");
        if (items == null) return;
        for (int index = 0; index < items.length(); index++) {
            JSONObject item = items.optJSONObject(index);
            if (item != null && hidesArguments(item)) item.remove("arguments");
        }
    }

    public static void scrubThread(JSONObject thread) {
        JSONArray turns = thread.optJSONArray("turns");
        if (turns == null) return;
        for (int index = 0; index < turns.length(); index++) {
            JSONObject turn = turns.optJSONObject(index);
            if (turn != null) scrubTurn(turn);
        }
    }
}
