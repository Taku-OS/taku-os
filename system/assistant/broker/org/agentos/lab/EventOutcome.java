package org.agentos.lab;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * How an event task really ended, from the structured tool receipts of its turn. A turn that merely
 * stopped talking is not a finished task: a call that was refused or failed decides the outcome until the
 * same tool gets a result for the same target. Nothing else the turn did answers for it. A confirmation the
 * user wants changed stays open until they approve a call that names it. Every runtime's receipts are read
 * by the one {@link #judge}. Model text is never read.
 */
final class EventOutcome {
    /** Why the task could not finish. The message is fixed text; its code localizes it in the GUI. */
    enum Obstacle {
        EVENT_NEEDS_PERMISSION("needs_user", "This scheduled task is not allowed to do what it needs."),
        EVENT_NEEDS_SIGN_IN("needs_user", "This scheduled task needs you to sign in first."),
        EVENT_NEEDS_CONFIRMATION("needs_user", "This scheduled task needs your confirmation to continue."),
        EVENT_TOOL_FAILED("failed", "This scheduled task could not get a result.");

        final String state, message;
        Obstacle(String state, String message) { this.state = state; this.message = message; }

        static Obstacle fromMessage(String message) {
            for (Obstacle value : values()) if (message != null && message.startsWith(value.message)) return value;
            return null;
        }

        /** What the turn added to the fixed message, or "". */
        String detail(String text) { return text.substring(message.length()).trim(); }
    }

    record Verdict(String state, String message) {}

    /** Calls that only manage the task itself: a failed one loses no result of the task. */
    private static final Set<String> HOUSEKEEPING = Set.of("events", "screen_status", "release_apps", "device_info", "list_shortcuts", "apps");
    private static final Set<String> SIGN_IN = Set.of("SIGN_IN_REQUIRED", "LOGIN_REQUIRED", "ACCOUNT_SETUP_REQUIRED", "NOT_CONNECTED", "UNAUTHORIZED");
    private static final Set<String> CONFIRMATION = Set.of("CONFIRMATION_REQUIRED", "CONFIRMATION_UNAVAILABLE", "CONFIRMATION_STALE",
            "STALE_CONFIRMATION", "TOO_LARGE_TO_CONFIRM", "USER_DENIED");
    private static final Set<String> PERMISSION = Set.of("PERMISSION_DENIED", "PERMISSION_REQUIRED", "PERMISSION_CHANGED", "READ_ONLY",
            "NOT_ALLOWED", "ACTION_BLOCKED", "USER_GRANT_REQUIRED");
    /** The `status` a tool answers with when it ran and has no result to give. */
    private static final Set<String> NO_RESULT = Set.of("unavailable", "error", "failed"), NOT_PERMITTED = Set.of("blocked", "denied");
    /** The answers of {@code confirm_action} that are not a yes. */
    private static final Set<String> UNCONFIRMED = Set.of("cancel", "deny", "modify");
    /** A connected service's own words for a missing or expired sign-in: it has no code of ours. */
    private static final Pattern SIGN_IN_ERROR = Pattern.compile("\\b(401|unauthori[sz]ed|unauthenticated|not[ _]authenticated|invalid[ _](grant|token|credentials)"
            + "|(token|credentials?|session)\\b.{0,40}\\b(expired|revoked|invalid)|(sign|log)(ged)?[ _-]?(in|out)|login|re-?auth\\w*|re-?connect|authentication)\\b",
            Pattern.CASE_INSENSITIVE);
    /** Arguments that say how to make a call, not what it is about: a retry may change them. */
    private static final Set<String> MANNER = Set.of("after", "durationSeconds", "limit", "reason", "requestId", "taskTitle", "timeoutSeconds", PhoneConfirmation.REVISES);
    /** These look at the one screen the task has, in whatever form. */
    private static final Set<String> SCREEN = Set.of("observe_background", "inspect_ui");

    private static final String REVISION = "revision ";

    /** What still stands in the way, by operation and target or by the confirmation to change, the latest last. */
    private final Map<String, Obstacle> open = new LinkedHashMap<>();
    /** Confirmations the user wanted changed, each with the first one of its chain. */
    private final Map<String, String> revisions = new HashMap<>();
    private Obstacle reported;
    private String reportedDetail = "";

    /** The bare tool name of a native call, whatever prefix its runtime adds. */
    static String toolName(JSONObject call) {
        String name = call.optString("tool");
        name = name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('/')) + 1);
        return name.startsWith("taku_phone__") ? name.substring("taku_phone__".length()) : name;
    }

    /** What a call is about, one key per target: the tool with the arguments that name it, and each app of a request for several. */
    private static Set<String> targets(String tool, Object arguments) throws Exception {
        if (!(arguments instanceof JSONObject args)) return Set.of(tool + "\n" + ProactiveEventContext.canonical(arguments));
        if (SCREEN.contains(tool)) return Set.of(tool);
        if (tool.equals("request_apps") && args.opt("packages") instanceof JSONArray packages && packages.length() > 0) {
            Set<String> keys = new LinkedHashSet<>();
            for (int i = 0; i < packages.length(); i++) keys.add(tool + "\n" + packages.optString(i));
            return keys;
        }
        JSONObject about = new JSONObject(args.toString());
        for (String key : MANNER) about.remove(key);
        return Set.of(tool + "\n" + ProactiveEventContext.canonical(about));
    }

    private static JSONObject arguments(JSONObject call) {
        JSONObject arguments = call.optJSONObject("arguments");
        return arguments == null ? new JSONObject() : arguments;
    }

    /** {@code refused}: the broker's permission gate stopped this call before it ran. */
    synchronized void answered(JSONObject call, JSONObject result, boolean refused) throws Exception {
        String tool = toolName(call);
        JSONObject receipt = !refused && tool.equals("confirm_action") ? object(text(result)) : null;
        String decision = receipt == null ? "" : receipt.optString("decision");
        if (decision.equals("modify")) { modified(call, receipt.optString("confirmationId")); return; }
        if (decision.equals("confirm")) approved(call);
        Obstacle obstacle = refused ? Obstacle.EVENT_NEEDS_PERMISSION : judge(tool, result != null && result.optBoolean("success"), result);
        record(targets(tool, arguments(call)), HOUSEKEEPING.contains(tool) && obstacle == Obstacle.EVENT_TOOL_FAILED ? null : obstacle);
    }

    /** The user wants [confirmationId] changed before it happens: this, and no failure of the call, is what is open now. */
    synchronized void modified(JSONObject call, String confirmationId) throws Exception {
        record(targets(toolName(call), arguments(call)), null);
        String first = revisions.getOrDefault(arguments(call).optString(PhoneConfirmation.REVISES), confirmationId);
        revisions.put(confirmationId, first);
        record(Set.of(REVISION + first), Obstacle.EVENT_NEEDS_CONFIRMATION);
    }

    /** The user said yes to this call. It settles the changes they asked for only where the call names them. */
    synchronized void approved(JSONObject call) {
        String first = revisions.get(arguments(call).optString(PhoneConfirmation.REVISES));
        if (first != null) record(Set.of(REVISION + first), null);
    }

    /** The turn ended while the user was still being asked. */
    synchronized void unanswered(JSONObject call) throws Exception { record(targets(toolName(call), arguments(call)), Obstacle.EVENT_NEEDS_CONFIRMATION); }

    /** A tool of the runtime itself. */
    synchronized void item(String name, Object arguments, Obstacle obstacle) throws Exception { record(targets("item " + name, arguments), obstacle); }

    private void record(Set<String> targets, Obstacle obstacle) {
        for (String target : targets) {
            open.remove(target);
            if (obstacle != null) open.put(target, obstacle);
        }
    }

    /** The turn itself reported, through its tool, what only the user can resolve. */
    synchronized void report(Obstacle obstacle, String detail) { reported = obstacle; reportedDetail = detail; }

    /** What needs the user comes before a plain failure, and the latest before an earlier one. */
    synchronized Verdict verdict(String completedMessage) {
        if (reported != null) return new Verdict(reported.state, (reported.message + " " + reportedDetail).trim());
        Obstacle end = null;
        for (Obstacle obstacle : open.values()) if (end == null || obstacle != Obstacle.EVENT_TOOL_FAILED || end == Obstacle.EVENT_TOOL_FAILED) end = obstacle;
        return end == null ? new Verdict("completed", completedMessage) : new Verdict(end.state, end.message);
    }

    /**
     * Why a finished call has no result, or null when it has one. {@code success} is the envelope's word:
     * a tool that ran can still say inside it that it is unavailable, was not signed in or was declined.
     */
    static Obstacle judge(String tool, boolean success, Object result) {
        String text = text(result);
        JSONObject body = object(text);
        if (body == null) return success ? null : coded(text.split("[^A-Z0-9_]", 2)[0], "");
        if (tool.equals("confirm_action") && UNCONFIRMED.contains(body.optString("decision"))) return Obstacle.EVENT_NEEDS_CONFIRMATION;
        String status = body.optString("status").toLowerCase(Locale.ROOT);
        boolean notPermitted = NOT_PERMITTED.contains(status);
        if (success && body.optBoolean("ok", true) && body.optBoolean("successful", true) && !notPermitted && !NO_RESULT.contains(status)) return null;
        JSONObject error = body.optJSONObject("error");
        String code = body.optString("code", error == null ? body.optString("error") : error.optString("code"));
        Obstacle obstacle = coded(code, error == null ? body.optString("error") : error.optString("message"));
        return obstacle == Obstacle.EVENT_TOOL_FAILED && notPermitted ? Obstacle.EVENT_NEEDS_PERMISSION : obstacle;
    }

    /** A receipt as an object, or null: not every receipt is one. */
    private static JSONObject object(String text) {
        try { return new JSONObject(text); } catch (Exception plain) { return null; }
    }

    private static Obstacle coded(String code, String error) {
        if (matches(code, SIGN_IN)) return Obstacle.EVENT_NEEDS_SIGN_IN;
        if (matches(code, CONFIRMATION)) return Obstacle.EVENT_NEEDS_CONFIRMATION;
        if (matches(code, PERMISSION)) return Obstacle.EVENT_NEEDS_PERMISSION;
        return SIGN_IN_ERROR.matcher(code + " " + error).find() ? Obstacle.EVENT_NEEDS_SIGN_IN : Obstacle.EVENT_TOOL_FAILED;
    }

    /** The text of a result in any runtime's envelope: native `contentItems`, MCP `structuredContent` or `content`, or the tool's bare answer. */
    private static String text(Object result) {
        if (result instanceof JSONArray items) return items.length() == 0 ? "" : text(items.opt(0));
        if (!(result instanceof JSONObject object)) return result == null || result == JSONObject.NULL ? "" : result.toString();
        for (String envelope : new String[]{"contentItems", "structuredContent", "content"})
            if (object.opt(envelope) instanceof JSONArray || object.opt(envelope) instanceof JSONObject) return text(object.opt(envelope));
        return object.has("text") && object.has("type") ? object.optString("text") : object.toString();
    }

    /** Codes are the plain condition or a tool's own variant of it (`PHOTOS_CONFIRMATION_REQUIRED`). */
    private static boolean matches(String code, Set<String> conditions) {
        for (String condition : conditions) if (code.equals(condition) || code.endsWith("_" + condition)) return true;
        return false;
    }
}
