package org.agentos.lab;

import java.util.Collection;
import java.util.Locale;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Bounded real-time progress for an active Live Talk task ({@code live/task-read}), from the
 * broker's live turn projection, plan and pending user requests. A step names only its tool or
 * command, never the arguments; a page is named by its host alone, without userinfo. Agent
 * messages, reasoning summaries, plan steps and question text that {@link OneTimeCodeFilter} flags
 * as a one-time code or credential are left out.
 */
public final class LiveTaskProgress {
    private LiveTaskProgress() {}

    private static final Pattern COMMAND_NAME = Pattern.compile("[A-Za-z0-9._+-]{1,40}");
    private static final Pattern HOST = Pattern.compile("[a-z0-9.:\\[\\]-]{1,253}");

    /** The fields progress needs from one turn, read under the view lock; strings are shared, not copied. */
    public static final class Turn {
        private int stepCount;
        private int doneSteps;
        private Step activeStep;
        private Step lastCompletedStep;
        private String note;
        private String reasoning;
    }

    private static final class Step {
        final String type;
        final String command;
        final String tool;
        final String actionType;
        final String actionUrl;
        /** The tool call's {@code url} argument, or its raw argument text when that still needs parsing. */
        final String argumentUrl;
        final String rawArguments;
        final String nativeAction;

        Step(JSONObject item, String type, String tool) {
            this.type = type;
            this.tool = tool;
            command = item.optString("command");
            JSONObject action = item.optJSONObject("action");
            actionType = action == null ? "" : action.optString("type");
            actionUrl = action == null ? "" : action.optString("url");
            Object arguments = item.opt("arguments");
            argumentUrl = arguments instanceof JSONObject ? ((JSONObject) arguments).optString("url") : "";
            rawArguments = arguments instanceof String ? (String) arguments : "";
            nativeAction = arguments instanceof JSONObject ? ((JSONObject) arguments).optString("action") : "";
        }
    }

    /**
     * Reads the items of {@code turn} after its last user message. Call while holding the lock that
     * guards {@code threadView}; it copies no JSON and parses nothing, so the lock is held briefly.
     */
    public static Turn capture(JSONObject threadView, String turn) {
        Turn captured = new Turn();
        JSONArray turns = threadView == null ? null : threadView.optJSONArray("turns");
        JSONObject turnView = null;
        if (turns != null) {
            for (int i = turns.length() - 1; i >= 0; i--) {
                JSONObject candidate = turns.optJSONObject(i);
                if (candidate != null && turn.equals(candidate.optString("id"))) {
                    turnView = candidate;
                    break;
                }
            }
        }
        JSONArray items = turnView == null ? null : turnView.optJSONArray("items");
        if (items == null) return captured;
        int lastUser = -1;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && "userMessage".equals(item.optString("type"))) lastUser = i;
        }
        for (int i = lastUser + 1; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String type = item.optString("type");
            if ("agentMessage".equals(type)) {
                String text = item.optString("text");
                if (!text.isBlank()) captured.note = text;
            } else if ("reasoning".equals(type)) {
                JSONArray summary = item.optJSONArray("summary");
                if (summary != null) {
                    for (int s = summary.length() - 1; s >= 0; s--) {
                        String part = summary.optString(s);
                        if (!part.isBlank()) { captured.reasoning = part; break; }
                    }
                }
            } else {
                Step step = step(item, type);
                if (step == null) continue;
                captured.stepCount++;
                String status = item.optString("status");
                boolean running = "inProgress".equals(status) || "in_progress".equals(status)
                        || (!item.has("status") && !item.optBoolean("_streamCompleted", true));
                if (running) captured.activeStep = step;
                else { captured.doneSteps++; captured.lastCompletedStep = step; }
            }
        }
        return captured;
    }

    private static Step step(JSONObject item, String type) {
        switch (type) {
            case "webSearch":
            case "commandExecution":
            case "fileChange":
            case "collabAgentToolCall":
            case "collabToolCall":
                return new Step(item, type, "");
            case "dynamicToolCall":
            case "mcpToolCall": {
                String tool = shortToolName(item.optString("tool"));
                return tool.isEmpty() ? null : new Step(item, type, tool);
            }
            default:
                return null;
        }
    }

    public static void append(
            JSONObject result,
            String thread,
            String turn,
            Turn captured,
            JSONObject nativeState,
            Collection<JSONObject> pendingRequests,
            boolean needsUser) throws JSONException {
        if (result == null || turn == null || turn.isEmpty() || captured == null) return;
        String waiting = null;
        if (needsUser) {
            if (pendingRequests != null) {
                for (JSONObject pending : pendingRequests) {
                    if (pending == null) continue;
                    JSONObject params = pending.optJSONObject("params");
                    if (params == null || !thread.equals(params.optString("threadId")) || !turn.equals(params.optString("turnId"))) {
                        continue;
                    }
                    // Identity of this question, so Live Talk announces each distinct question once.
                    String key = pending.optString("key");
                    if (!key.isEmpty() && key.length() <= 128) result.put("pendingKey", key);
                    JSONObject args = params.optJSONObject("arguments");
                    if (args != null && args.optBoolean("isSecret")) {
                        waiting = "Waiting for private input on screen";
                    } else {
                        String prompt = args == null ? "" : firstNonBlank(
                                args.optString("question"), args.optString("prompt"), args.optString("message"));
                        if (prompt.isEmpty()) prompt = pending.optString("reason");
                        String question = safeSnippet(prompt, 180);
                        waiting = question.isEmpty()
                                ? "Waiting for user input on screen"
                                : "Waiting for user: " + question;
                    }
                    break;
                }
            }
            if (waiting == null) waiting = "Waiting for user input on screen";
        }

        if (captured.stepCount > 0) result.put("stepCount", captured.stepCount);
        if (waiting != null) {
            result.put("progress", boundUtf16(waiting, 400));
            return;
        }
        String planHint = formatPlanHint(nativeState == null ? null : nativeState.optJSONObject("plan"));
        StringBuilder progress = new StringBuilder();
        if (captured.activeStep != null) {
            progress.append(label(captured.activeStep));
            if (captured.doneSteps > 0) progress.append(" (step ").append(captured.doneSteps + 1).append(')');
        } else if (captured.lastCompletedStep != null) {
            progress.append("Completed ").append(captured.doneSteps).append(captured.doneSteps == 1 ? " step" : " steps")
                    .append(" (last: ").append(label(captured.lastCompletedStep)).append(')');
        }
        if (planHint != null) {
            if (progress.length() > 0) progress.append(" — ");
            progress.append(planHint);
        }
        String note = safeSnippet(captured.note, 160);
        if (note.isEmpty()) note = safeSnippet(captured.reasoning, 140);
        if (!note.isEmpty()) {
            if (progress.length() > 0) progress.append(" — ");
            progress.append(note);
        }
        if (progress.length() > 0) result.put("progress", boundUtf16(progress.toString(), 400));
    }

    /**
     * The steps of one task turn for Live Talk's {@code history scope=task}, under the same rules as
     * progress: the user's messages as written; agent messages and reasoning summaries bounded and left
     * out when {@link OneTimeCodeFilter} flags them; each tool or command step named by its label only
     * (no arguments, a page by its host). Items progress does not name are left out. Empty for no turn.
     */
    public static JSONArray historySteps(JSONObject turn) throws JSONException {
        JSONArray out = new JSONArray();
        JSONArray items = turn == null ? null : turn.optJSONArray("items");
        if (items == null) return out;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String type = item.optString("type");
            String text;
            switch (type) {
                case "userMessage": {
                    JSONArray content = item.optJSONArray("content");
                    StringBuilder words = new StringBuilder();
                    for (int c = 0; content != null && c < content.length(); c++) {
                        JSONObject part = content.optJSONObject(c);
                        if (part == null || !"text".equals(part.optString("type"))) continue;
                        if (words.length() > 0) words.append('\n');
                        words.append(part.optString("text"));
                    }
                    text = boundUtf16(words.toString().trim(), HISTORY_MESSAGE_CHARS);
                    break;
                }
                case "agentMessage": {
                    String raw = item.optString("text");
                    text = raw.startsWith("@taku.reply/") ? "" : safeSnippet(raw, HISTORY_MESSAGE_CHARS);
                    break;
                }
                case "reasoning": {
                    JSONArray summary = item.optJSONArray("summary");
                    StringBuilder joined = new StringBuilder();
                    for (int s = 0; summary != null && s < summary.length(); s++) {
                        if (joined.length() > 0) joined.append(' ');
                        joined.append(summary.optString(s));
                    }
                    text = safeSnippet(joined.toString(), 300);
                    break;
                }
                default: {
                    Step step = step(item, type);
                    text = step == null ? "" : label(step);
                }
            }
            if (!text.isEmpty()) out.put(new JSONObject().put("type", type).put("text", text));
        }
        return out;
    }

    private static final int HISTORY_MESSAGE_CHARS = 2_400;

    private static String formatPlanHint(JSONObject planObj) {
        if (planObj == null) return null;
        JSONArray steps = planObj.optJSONArray("plan");
        if (steps == null || steps.length() == 0) return null;
        int total = steps.length();
        int done = 0;
        String inProgress = null;
        for (int i = 0; i < total; i++) {
            JSONObject entry = steps.optJSONObject(i);
            if (entry == null) continue;
            String st = entry.optString("status");
            if ("completed".equals(st)) done++;
            else if (inProgress == null && ("in_progress".equals(st) || "inProgress".equals(st))) {
                String text = safeSnippet(entry.optString("step"), 80);
                if (!text.isEmpty()) inProgress = text;
            }
        }
        if (inProgress != null) return "Plan " + Math.min(done + 1, total) + "/" + total + ": " + inProgress;
        return done > 0 ? "Plan " + done + "/" + total + " done" : null;
    }

    private static String label(Step step) {
        switch (step.type) {
            case "webSearch":
                return "openPage".equals(step.actionType) && !step.actionUrl.isEmpty() ? reading(step.actionUrl) : "Searching the web";
            case "commandExecution": {
                String name = commandName(step.command);
                return name.isEmpty() ? "Running a command" : "Running " + name;
            }
            case "fileChange":
                return "Editing files";
            case "collabAgentToolCall":
            case "collabToolCall":
                return "Working with another agent";
            default:
                break;
        }
        String url = step.argumentUrl;
        if (url.isEmpty() && !step.rawArguments.isEmpty()) {
            JSONObject parsed = parseArgs(step.rawArguments);
            if (parsed != null) url = parsed.optString("url");
        }
        if (url.startsWith("http://") || url.startsWith("https://")) return reading(url);
        switch (step.tool) {
            case "open_app":
                return "Opening an app";
            case "observe_background":
            case "observe":
            case "screenshot":
                return "Looking at the screen";
            case "tap":
                return "Tapping on the screen";
            case "swipe":
            case "scroll":
                return "Scrolling on the screen";
            case "type_text":
                return "Typing";
            case "press_key":
            case "back":
            case "home":
                return "Navigating on the phone";
            case "quick_actions": {
                JSONObject args = step.nativeAction.isEmpty() ? parseArgs(step.rawArguments) : null;
                return switch (step.nativeAction.isEmpty() ? (args == null ? "" : args.optString("action")) : step.nativeAction) {
                    case "screenshot" -> "Capturing the screen";
                    case "screen_record_start" -> "Starting screen recording";
                    case "screen_record_stop" -> "Saving screen recording";
                    case "clipboard_get" -> "Reading clipboard";
                    case "clipboard_set", "clipboard_clear" -> "Updating clipboard";
                    case "wallpaper_set" -> "Applying wallpaper";
                    case "wallpaper_get" -> "Checking wallpaper";
                    default -> "Checking screen recording";
                };
            }
            case "camera":
            case "recorder":
            case "calls":
            case "sms": {
                JSONObject args = step.nativeAction.isEmpty() ? parseArgs(step.rawArguments) : null;
                String action = step.nativeAction.isEmpty() ? (args == null ? "" : args.optString("action")) : step.nativeAction;
                if (step.tool.equals("camera")) return action.equals("record_video") ? "Recording a video" : action.equals("capture_photo") ? "Taking a photo" : "Checking camera";
                if (step.tool.equals("calls")) return action.equals("place_call") ? "Placing a phone call" : "Checking calls";
                if (step.tool.equals("sms")) return action.equals("send_mms") ? "Sending an MMS" : action.equals("send") ? "Sending an SMS" : "Checking messages";
                return switch (action) {
                    case "play" -> "Playing a voice memo";
                    case "pause", "stop_playback" -> "Controlling voice memo playback";
                    case "start" -> "Recording a voice memo";
                    default -> "Checking voice memos";
                };
            }
            case "apps": {
                JSONObject args = parseArgs(step.rawArguments);
                String action = args == null ? "" : args.optString("action");
                return switch (action) {
                    case "launch" -> "Opening an app";
                    case "set_permission", "revoke_permission" -> "Changing app permissions";
                    default -> "Checking installed apps";
                };
            }
            case "calculator": return "Calculating";
            case "updater": return "Checking system version";
            case "backup": {
                JSONObject args = parseArgs(step.rawArguments);
                return args != null && args.optString("action").equals("trigger_backup") ? "Requesting a backup" : "Checking backup status";
            }
            case "device_settings": {
                JSONObject args = parseArgs(step.rawArguments);
                return args != null && args.optString("action").equals("set_ringer_mode") ? "Changing ringer mode" : "Checking device settings";
            }
            case "device_info":
                return "Checking the phone";
            case "screen_status":
                return "Checking background screens";
            case "release_apps":
                return "Releasing background apps";
            default:
                return "Using " + cleanSnippet(step.tool.replace('_', ' '), 48);
        }
    }

    private static String reading(String url) {
        String host = hostOf(url);
        return host.isEmpty() ? "Reading a web page" : "Reading " + host;
    }

    /**
     * The executable's name, without its path or arguments. A shell wrapper ({@code bash -lc "..."})
     * is named by the first word of its script instead. Anything else is no name at all.
     */
    static String commandName(String command) {
        if (command == null || command.isBlank()) return "";
        String[] words = command.trim().split("\\s+");
        String name = baseName(words[0]);
        if ((name.equals("bash") || name.equals("sh") || name.equals("zsh")) && words.length > 2 && words[1].matches("-[a-z]*c")) {
            name = baseName(words[2]);
        }
        return COMMAND_NAME.matcher(name).matches() ? name : "";
    }

    private static String baseName(String word) {
        String bare = word.replaceAll("^['\"(]+|['\";)]+$", "");
        int slash = bare.lastIndexOf('/');
        return slash >= 0 ? bare.substring(slash + 1) : bare;
    }

    /** Lower-case host (and port) of {@code url}, with any {@code user:pass@} userinfo dropped. */
    static String hostOf(String url) {
        int scheme = url.indexOf("://");
        String rest = scheme >= 0 ? url.substring(scheme + 3) : url;
        int end = rest.length();
        for (char separator : new char[] {'/', '?', '#'}) {
            int index = rest.indexOf(separator);
            if (index >= 0 && index < end) end = index;
        }
        String authority = rest.substring(0, end);
        int at = authority.lastIndexOf('@');
        String host = (at >= 0 ? authority.substring(at + 1) : authority).toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) host = host.substring(4);
        return HOST.matcher(host).matches() ? host : "";
    }

    private static String shortToolName(String tool) {
        if (tool == null || tool.isEmpty()) return "";
        int idx = tool.lastIndexOf("__");
        String tail = idx >= 0 ? tool.substring(idx + 2) : tool;
        int slash = Math.max(tail.lastIndexOf('/'), tail.lastIndexOf('.'));
        return slash >= 0 ? tail.substring(slash + 1) : tail;
    }

    private static JSONObject parseArgs(String raw) {
        try { return new JSONObject(raw); } catch (Exception ignored) { return null; }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v.trim();
        return "";
    }

    /** Agent-written text, bounded; empty when the whole text carries a one-time code or credential. */
    private static String safeSnippet(String raw, int limit) {
        if (raw == null || raw.isBlank() || OneTimeCodeFilter.matches(raw)) return "";
        return cleanSnippet(raw, limit);
    }

    private static String cleanSnippet(String raw, int limit) {
        if (raw == null || raw.isBlank()) return "";
        String collapsed = raw.trim().replaceAll("\\s+", " ");
        return boundUtf16(collapsed, limit);
    }

    private static String boundUtf16(String text, int limit) {
        if (text.length() <= limit) return text;
        int end = limit;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }
}
