package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What the task loop needs to know about automatic reminders' turns ({@link FeedAgent}), without
 * depending on it: which conversations are hidden, that a Feed turn started, and which model of a
 * catalog is the cheaper one. {@link FeedAgent#install} fills the hooks in; until then nothing is
 * hidden and nothing is counted.
 */
final class FeedTurns {
    static volatile Predicate<String> hiddenThread = thread -> false;
    static volatile Consumer<JSONObject> started = request -> {};

    private FeedTurns() {}

    static boolean hidden(String thread) {
        return thread != null && !thread.isEmpty() && hiddenThread.test(thread);
    }

    /** Whether the task {@code id} is a Feed turn: its record is marked or names a hidden conversation. */
    static boolean hiddenTask(File tasks, String id) {
        if (id == null || !id.matches("[0-9]{1,20}")) return false;
        try {
            JSONObject request = new JSONObject(new String(Files.readAllBytes(new File(new File(tasks, id), "request.json").toPath()), StandardCharsets.UTF_8));
            return request.optBoolean("feedAgent") || hidden(request.optString("conversationId"));
        } catch (Exception unreadable) {
            return false;
        }
    }

    /** {@code thread/list} without the hidden conversations. */
    static void filterThreads(JSONObject list) {
        JSONArray data = list == null ? null : list.optJSONArray("data");
        if (data == null) return;
        JSONArray kept = new JSONArray();
        for (int index = 0; index < data.length(); index++) {
            JSONObject row = data.optJSONObject(index);
            if (row == null || !hidden(row.optString("id"))) kept.put(data.opt(index));
        }
        try { list.put("data", kept); } catch (Exception impossible) { /* an array always fits */ }
    }

    /** From a runtime's model catalog: the first model named like a smaller, cheaper tier, or null. */
    static String economyModel(JSONArray models) {
        if (models == null) return null;
        String[] tiers = {"luna", "nano", "mini", "lite", "flash", "haiku", "small", "fast"};
        for (String tier : tiers) for (int index = 0; index < models.length(); index++) {
            JSONObject model = models.optJSONObject(index);
            String id = model == null ? models.optString(index) : model.optString("model", model.optString("id"));
            String name = (id + " " + (model == null ? "" : model.optString("name") + " " + model.optString("displayName"))).toLowerCase(Locale.ROOT);
            if (!id.isEmpty() && !(model != null && model.optBoolean("hidden")) && Pattern.compile("(^|[^a-z])" + tier + "([^a-z]|$)").matcher(name).find()) return id;
        }
        return null;
    }
}
