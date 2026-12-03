package org.agentos.lab;

import org.json.JSONObject;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a running turn is doing right now, kept in the thread's native state as {@code step} for the
 * chat's pinned Task capsules ("Searching a hotel", Figma 1725:1986). Read through
 * {@code readSession}'s {@code native.step}, including its {@code statusOnly} form:
 * <ul>
 *   <li>{@code type}: the item at work now: a tool type ({@code webSearch}, {@code commandExecution},
 *   {@code fileChange}, {@code mcpToolCall}, {@code dynamicToolCall}, ...), {@code reasoning}, or
 *   {@code agentMessage} while the reply is written;</li>
 *   <li>{@code tool}, {@code server}, {@code namespace}: a tool call's own names, as its item carries them;</li>
 *   <li>{@code title}: the heading of the turn's latest reasoning summary ("Searching for hotels"),
 *   kept while later tools run, since it says why they run.</li>
 * </ul>
 * It starts empty with each turn and is removed when the turn ends. Nothing is inferred: every field
 * is copied from the runtime's own items, bounded in length.
 */
final class TurnStep {
    private TurnStep() {}

    static final int MAX_TITLE = 60;
    static final int MAX_NAME = 80;
    /** Summary text kept per reasoning item while its heading is still arriving. */
    private static final int MAX_SUMMARY = 240;
    private static final Set<String> TRACKED = Set.of("reasoning", "agentMessage", "commandExecution", "fileChange",
            "mcpToolCall", "dynamicToolCall", "webSearch", "collabAgentToolCall", "collabToolCall", "imageGeneration");
    /** A Codex reasoning summary opens with its heading in bold: "**Searching for hotels**". */
    private static final Pattern HEADING = Pattern.compile("^\\s*\\*\\*([^*\\n]{1,200})\\*\\*");

    static String clip(String text, int max) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max - 1).trim() + "…";
    }

    /** Updates [state] (one thread's native state) for a runtime event of that thread. */
    static void observe(JSONObject state, String method, JSONObject params) {
        try {
            switch (method) {
                case "turn/started":
                case "turn/completed":
                    state.remove("step");
                    state.remove("stepSummary");
                    return;
                case "item/started": {
                    JSONObject item = params.optJSONObject("item");
                    String type = item == null ? "" : item.optString("type");
                    if (!TRACKED.contains(type)) return;
                    JSONObject previous = state.optJSONObject("step");
                    JSONObject step = new JSONObject().put("type", type);
                    for (String key : new String[]{"tool", "server", "namespace"}) {
                        // A JSON null reads as the text "null" on Android: no name, not a tool called "null".
                        if (item.isNull(key)) continue;
                        String value = item.optString(key).trim();
                        if (!value.isEmpty() && !"null".equals(value)) step.put(key, clip(value, MAX_NAME));
                    }
                    if (previous != null && previous.has("title")) step.put("title", previous.getString("title"));
                    state.put("step", step);
                    return;
                }
                case AgentSessionReducer.REASONING_SUMMARY_DELTA: {
                    String item = params.optString("itemId");
                    JSONObject summary = state.optJSONObject("stepSummary");
                    String key = item + "/" + params.optInt("summaryIndex");
                    String text = summary != null && key.equals(summary.optString("key")) ? summary.optString("text") : "";
                    if (text.length() >= MAX_SUMMARY) return;
                    text = (text + params.optString("delta")).substring(0, Math.min(MAX_SUMMARY, text.length() + params.optString("delta").length()));
                    state.put("stepSummary", new JSONObject().put("key", key).put("text", text));
                    Matcher heading = HEADING.matcher(text);
                    if (!heading.find()) return;
                    JSONObject step = state.optJSONObject("step");
                    if (step == null) { step = new JSONObject().put("type", "reasoning"); state.put("step", step); }
                    step.put("title", clip(heading.group(1), MAX_TITLE));
                    return;
                }
                default:
            }
        } catch (Exception ignored) {
            // A malformed event leaves the last step in place; the capsule falls back to "Working".
        }
    }
}
