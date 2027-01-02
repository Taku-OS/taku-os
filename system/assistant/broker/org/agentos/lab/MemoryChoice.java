package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/** Trusted user-turn provenance lives in the Broker, never in a model-supplied argument. */
final class MemoryChoice {
    private record Words(String turn, String text) {}
    private static final Map<String, Words> live = new ConcurrentHashMap<>();

    static void started(String thread, String turn, String text) {
        live.put(thread, new Words(turn, text));
    }
    static void steered(String thread, String turn, String text) {
        live.computeIfPresent(thread, (id, old) -> old.turn.equals(turn) ? new Words(turn, text) : old);
    }
    static void ended(String thread, String turn) {
        live.computeIfPresent(thread, (id, old) -> turn.isEmpty() || old.turn.equals(turn) ? null : old);
    }
    static void clear() { live.clear(); }

    private final String thread;
    private final Words words;
    private final String action, quote, previous, id;
    private final int revision;
    private final JSONObject schedule;

    private static JSONObject slot(JSONObject value) throws Exception {
        java.time.ZoneId zone = java.time.ZoneId.of(value.getString("zone"));
        java.time.LocalDateTime start = java.time.LocalDateTime.parse(value.getString("start"));
        java.time.LocalDateTime end = java.time.LocalDateTime.parse(value.getString("end"));
        if (!end.isAfter(start) || start.getSecond()!=0 || start.getNano()!=0 || end.getSecond()!=0 || end.getNano()!=0
                || zone.getRules().getValidOffsets(start).size()!=1
                || zone.getRules().getValidOffsets(end).size()!=1)
            throw new IOException("MEMORY_AMBIGUOUS_TIME");
        return new JSONObject().put("start",start.toString()).put("end",end.toString()).put("zone",zone.getId());
    }

    private static String line(JSONObject args, String field) throws Exception {
        String text = args.getString(field).strip();
        if (text.isEmpty() || text.length() > 96 || text.codePoints().anyMatch(Character::isISOControl))
            throw new IOException("MEMORY_SHORT_QUOTE_REQUIRED");
        return text;
    }

    MemoryChoice(JSONObject call, boolean save) throws Exception {
        thread = call.getString("threadId");
        words = live.get(thread);
        if (words == null || !words.turn.equals(call.getString("turnId")))
            throw new IOException("MEMORY_USER_TURN_REQUIRED");
        if (words.text.length() > 8000 || OneTimeCodeFilter.matches(words.text))
            throw new IOException("MEMORY_SOURCE_UNAVAILABLE");
        JSONObject args = call.getJSONObject("arguments");
        action = save ? "remember" : args.getString("action");
        if (!save && !java.util.Set.of("edit", "stop", "allow", "forget").contains(action))
            throw new IOException("INVALID_MEMORY_ACTION");
        if (args.has("schedule") && !(save || action.equals("edit"))) throw new IOException("INVALID_MEMORY_ACTION");
        schedule = args.has("schedule") ? slot(args.getJSONObject("schedule")) : null;
        previous = save ? "" : line(args, "previous");
        id = save ? "" : args.getString("id");
        revision = save ? 0 : args.getInt("revision");
        quote = save || action.equals("edit") ? line(args, "text") : "";
        if (!words.text.contains(quote)) throw new IOException("MEMORY_USER_QUOTE_REQUIRED");
    }

    /** Letting the assistant use an entry again is the user's own decision in every permission mode. */
    boolean needsAnswer() { return action.equals("allow"); }

    JSONObject card() throws Exception {
        boolean zh = words.text.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN);
        String question, summary = null;
        JSONArray options = new JSONArray();
        if (action.equals("remember")) {
            question = zh ? "要记住你说的「" + quote + "」吗？允许使用后，相关回答可将这条内容提供给所选模型。不会开启其他记录。"
                    : "Save “" + quote + "”? Allow use to share just this with your selected AI.";
            options.put(zh ? "保存并允许使用" : "Save and allow use").put(zh ? "只保存" : "Save privately");
        } else {
            question = switch (action) {
                case "edit" -> zh ? "把「" + previous + "」改为「" + quote + "」？" : "Replace “" + previous + "” with “" + quote + "”?";
                case "stop" -> zh ? "停止让助手使用「" + previous + "」？仍保留在本机。" : "Stop AI use of “" + previous + "”? Keep on device.";
                case "allow" -> zh ? "允许助手使用「" + previous + "」？相关回答可将这条内容提供给所选模型。"
                        : "Allow AI use of “" + previous + "”? It can be shared with your selected AI.";
                default -> zh ? "忘记「" + previous + "」？原聊天保留。" : "Forget “" + previous + "”? Original chat stays.";
            };
            options.put(zh ? "确认" : "Confirm");
        }
        if (schedule != null) {
            String start = schedule.getString("start").replace('T',' ');
            String end = schedule.getString("end").replace('T',' ');
            if (start.regionMatches(0,end,0,10)) end = end.substring(11);
            String when = start + "–" + end + " " + schedule.getString("zone");
            // The chat card renders summary separately. Keep both exact quotes visible even
            // when a reschedule would exceed the generic 160-character question limit.
            if (action.equals("edit")) {
                question = zh ? "把我的安排改到 "+when+"？" : "Move my plan to "+when+"?";
                summary = zh ? "原安排「"+previous+"」\n新安排「"+quote+"」\n仅更改 Taku 中的记忆。"
                        : "From “"+previous+"”\nTo “"+quote+"”\nOnly the memory in Taku will change.";
            } else {
                question = zh ? "记住我的安排 "+when+"？" : "Save my plan for "+when+"?";
                summary = zh ? "「"+quote+"」\n仅存 Taku，不写日历。允许使用后可用于回答和邀请比对。"
                        : "“"+quote+"”\nSaved in Taku only. Allow use for answers and invitation checks.";
            }
        }
        if (question.length() > 160) throw new IOException("MEMORY_USE_LOCAL_EDITOR");
        options.put(zh ? (action.equals("remember") ? "暂不保存" : "取消") : "Cancel");
        return new JSONObject().put("threadId", thread).put("turnId", words.turn).put("memoryChoice", true)
                .put("arguments", new JSONObject().put("question", question).put("summary", summary).put("options", options));
    }

    JSONObject approved(int choice) throws Exception {
        if (live.get(thread) != words) throw new IOException("MEMORY_SOURCE_CHANGED");
        boolean save = action.equals("remember");
        if (choice == (save ? 2 : 1)) return null;
        if (choice != 0 && !(save && choice == 1)) throw new IOException("INVALID_MEMORY_CHOICE");
        return command(choice == 0);
    }

    JSONObject direct(boolean allowUse) throws Exception {
        if (live.get(thread) != words) throw new IOException("MEMORY_SOURCE_CHANGED");
        return command(allowUse);
    }

    private JSONObject command(boolean allowUse) throws Exception {
        boolean save = action.equals("remember");
        JSONObject args = save
                ? new JSONObject().put("thread", thread).put("turn", words.turn).put("speaker", "user")
                    .put("text", words.text).put("quote", quote).put("allowUse", allowUse)
                : new JSONObject().put("id", id).put("revision", revision).put("previous", previous)
                    .put("action", action.equals("stop") ? "use" : action).put("allowUse", false).put("text", quote);
        if (schedule != null) args.put("schedule", new JSONObject(schedule.toString()));
        if (!save) args.put("sourceTurn", new JSONObject().put("thread",thread).put("turn",words.turn)
                .put("speaker","user").put("text",words.text));
        return new JSONObject().put("threadId", thread).put("turnId", words.turn)
                .put("tool", save ? "memory_remember" : "memory_manage").put("arguments", args);
    }
}
