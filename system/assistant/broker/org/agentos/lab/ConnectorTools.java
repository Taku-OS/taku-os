package org.agentos.lab;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The model's side of connectors: three tools under {@code taku_connectors}, however many apps the
 * user connects. The model lists the connected apps, searches one app's tools, then runs a tool.
 * Everything goes through {@link Connectors}, the same state the Connector page shows.
 *
 * A tool that changes something never runs on the model's word. The bridge shows the user the
 * native confirmation card built by {@link #card} and runs the tool only after they confirm.
 */
final class ConnectorTools {
    static final String NAMESPACE = "taku_connectors";

    private ConnectorTools() {}

    static JSONObject definition() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(tool("list_apps",
                "List the outside apps (Gmail, Slack, Notion, Google Calendar, ...) and which ones the user has connected to Taku."
                        + " Only connected apps can be used. If the app a request needs is not connected, tell the user to connect it on the Connector page; you cannot connect it for them.",
                new JSONObject()));
        tools.put(tool("search_tools",
                "Find the tools of one connected app. Returns each tool's name, what it does, its risk (read, write or high_risk), its permission (allow or ask) and its input schema. Tools the user blocked are not listed."
                        + " Search with a few words for what you need, such as \"send email\" or \"list events\". Read the input schema before running a tool.",
                new JSONObject()
                        .put("app", new JSONObject().put("type", "string").put("maxLength", 40).put("description", "App id from list_apps, e.g. gmail"))
                        .put("query", new JSONObject().put("type", "string").put("maxLength", 200))));
        tools.put(tool("execute",
                "Run one tool of a connected app with the user's account. Each tool has a permission the user chose (search_tools shows it): allow runs at once,"
                        + " ask first shows the user a confirmation card with these exact arguments and runs only if they confirm (by default reads are allowed and anything that creates, changes, sends or deletes asks);"
                        + " if they decline or ask for changes, do not retry unchanged. The card shows every argument in full, so an action with more than about 3,500 characters of arguments is refused (TOO_LARGE_TO_CONFIRM): keep it short or split it."
                        + " Never claim an action happened unless the result says successful, and never repeat an action whose result is OUTCOME_UNKNOWN without first checking whether it happened.",
                new JSONObject()
                        .put("app", new JSONObject().put("type", "string").put("maxLength", 40).put("description", "App id from list_apps"))
                        .put("tool", new JSONObject().put("type", "string").put("maxLength", 160).put("description", "Tool name from search_tools"))
                        .put("arguments", new JSONObject().put("type", "string").put("maxLength", 64000)
                                .put("description", "The tool's input as a JSON object string matching its input schema, e.g. {\"query\":\"is:unread\"}"))));
        return new JSONObject().put("type", "namespace").put("name", NAMESPACE)
                .put("description", "The user's connected apps and services outside the phone (email, chat, documents, calendars, code hosting and more), reached with the accounts they connected on the Connector page. Prefer these over operating the app's screen when the app is connected.")
                .put("tools", tools);
    }

    /** A function tool whose listed properties are all required, as the runtime's dynamic tools expect. */
    private static JSONObject tool(String name, String description, JSONObject properties) throws Exception {
        JSONArray required = new JSONArray();
        for (java.util.Iterator<String> keys = properties.keys(); keys.hasNext();) required.put(keys.next());
        return new JSONObject().put("type", "function").put("name", name).put("description", description)
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", properties)
                        .put("required", required).put("additionalProperties", false));
    }

    static boolean handles(JSONObject call) {
        return call.optString("tool").startsWith(NAMESPACE) || call.optString("namespace").equals(NAMESPACE);
    }

    /** {@code list_apps}, {@code search_tools} or {@code execute}; empty for anything else. */
    static String name(JSONObject call) {
        String tool = call.optString("tool");
        // The runtime may qualify a tool with its namespace: taku_connectors.execute, taku_connectors__execute.
        for (String name : new String[] {"list_apps", "search_tools", "execute"})
            if (tool.equals(name) || tool.endsWith("." + name) || tool.endsWith("/" + name) || tool.endsWith("__" + name)) return name;
        return "";
    }

    /** The {@code execute} call's arguments as the object for {@link Connectors}. */
    static JSONObject toolArguments(JSONObject arguments) throws Exception {
        Object raw = arguments.opt("arguments");
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw == null || JSONObject.NULL.equals(raw) || raw instanceof String && ((String) raw).isBlank()) return new JSONObject();
        if (!(raw instanceof String)) throw new Connectors.Failure("INVALID_ARGUMENT", "arguments must be a JSON object string");
        try {
            return new JSONObject((String) raw);
        } catch (Exception invalid) {
            throw new Connectors.Failure("INVALID_ARGUMENT", "arguments must be a JSON object string");
        }
    }

    /** Runs a call that needs no confirmation and returns the text the model reads. */
    static JSONObject run(Connectors connectors, String name, JSONObject arguments, boolean confirmed) throws Exception {
        switch (name) {
            case "list_apps": {
                JSONObject list = connectors.control(new JSONObject().put("action", "list"));
                JSONArray connected = new JSONArray(), available = new JSONArray();
                JSONArray apps = list.getJSONArray("apps");
                for (int index = 0; index < apps.length(); index++) {
                    JSONObject app = apps.getJSONObject(index);
                    JSONObject entry = new JSONObject().put("app", app.getString("id")).put("name", app.getString("name"));
                    if (app.optBoolean("readOnly")) entry.put("readOnly", true);
                    if (app.getString("state").equals("connected")) {
                        if (app.has("accountLabel")) entry.put("account", app.getString("accountLabel"));
                        connected.put(entry);
                    } else {
                        if (app.optBoolean("needsAttention")) entry.put("note", "The user must sign in again on the Connector page");
                        available.put(entry);
                    }
                }
                JSONObject result = new JSONObject().put("connected", connected).put("notConnected", available);
                if (!list.optBoolean("signedIn")) result.put("note", "The user is not signed in to their Taku account; connectors need it");
                else if (list.has("gateway")) result.put("note", "The connector service is failing right now (" + list.optString("code") + "), so "
                        + (list.optBoolean("stale") ? "this list may be out of date" : "which apps are connected is unknown; none is shown as connected") + ". Try again later");
                return result;
            }
            case "search_tools":
                return connectors.control(new JSONObject().put("action", "tools").put("id", arguments.optString("app"))
                        .put("query", arguments.optString("query")).put("limit", 12));
            case "execute":
                return connectors.control(new JSONObject().put("action", "execute").put("id", arguments.optString("app"))
                        .put("tool", arguments.optString("tool")).put("arguments", toolArguments(arguments)).put("confirmed", confirmed));
            default:
                throw new Connectors.Failure("UNSUPPORTED_CONNECTOR_ACTION", "Unknown connectors tool");
        }
    }

    /**
     * A connector card keeps one field per block of the bottom surface (8 blocks), each value at
     * most what {@code PhoneConfirmation} accepts in UTF-16 units.
     */
    private static final int CARD_FIELDS = 8, FIELD_CHARS = 500;

    /**
     * The confirmation card ({@code PhoneConfirmation} shape) for a tool that changes something:
     * the app and action as the title, the outside account it will run in ({@code account}, when
     * the gateway names it), then every argument the tool will run with, in full.
     *
     * The user confirms what the card shows, so nothing is cut: a long value continues in the next
     * field, and arguments beyond the fields the card has are shown together as JSON. An action
     * that still does not fit is refused ({@code TOO_LARGE_TO_CONFIRM}) rather than shown in part.
     * Only arguments with no value (null or empty text) are left out.
     */
    static JSONObject card(Connectors.App app, String tool, String risk, JSONObject arguments, String account) throws Exception {
        String action = action(app, tool);
        boolean highRisk = risk.equals("high_risk");
        // A high-risk action keeps one field for its warning.
        int capacity = highRisk ? CARD_FIELDS - 1 : CARD_FIELDS;
        java.util.List<String> keys = new java.util.ArrayList<>();
        long size = 0;
        for (java.util.Iterator<String> names = arguments.keys(); names.hasNext();) {
            String key = names.next();
            String text = shown(arguments.opt(key));
            if (text.isEmpty()) continue;
            keys.add(key);
            size += text.length();
        }
        java.util.List<JSONObject> rows = null;
        if (keys.isEmpty()) {
            rows = java.util.List.of(new JSONObject().put("label", "Action").put("value", cap(action, FIELD_CHARS)).put("style", "fact"));
        } else if (size <= (long) capacity * FIELD_CHARS) {
            // As many arguments as possible get a field of their own; the rest share fields as JSON.
            for (int own = keys.size(); own >= 0 && rows == null; own--) {
                java.util.List<JSONObject> attempt = new java.util.ArrayList<>();
                for (String key : keys.subList(0, own)) fields(attempt, label(key), shown(arguments.opt(key)));
                if (own < keys.size()) {
                    JSONObject rest = new JSONObject();
                    for (String key : keys.subList(own, keys.size())) rest.put(key, arguments.opt(key));
                    fields(attempt, "Other details", clean(rest.toString()));
                }
                if (attempt.size() <= capacity) rows = attempt;
            }
        }
        if (rows == null) throw new Connectors.Failure("TOO_LARGE_TO_CONFIRM", "This action has more detail than the confirmation card can show the user in full (at most "
                + capacity + " fields of " + FIELD_CHARS + " characters). Nothing was run. Shorten it or split it into smaller actions");
        JSONArray fields = new JSONArray();
        for (JSONObject row : rows) fields.put(row);
        if (highRisk) fields.put(new JSONObject().put("label", "Note").put("value", "This sends, publishes or deletes something and may not be reversible").put("style", "notice"));
        return new JSONObject().put("title", cap(clean(app.name + ": " + action), 120))
                .put("summary", cap(clean("Taku will do this in your " + app.name + " account" + (clean(account).isEmpty() ? "." : " (" + cap(clean(account), 120) + ").")), 300))
                .put("fields", fields).put("confirmLabel", "Confirm");
    }

    /** One field for {@code text}, or several when it is longer than a field: "Body", "Body (2)", ... */
    private static void fields(java.util.List<JSONObject> rows, String label, String text) throws Exception {
        String name = cap(clean(label).isEmpty() ? "Value" : clean(label), 70);
        for (int start = 0, part = 1; start < text.length(); part++) {
            int end = Math.min(start + FIELD_CHARS, text.length());
            // Never split a character outside the basic plane across two fields.
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            rows.add(new JSONObject().put("label", part == 1 ? name : name + " (" + part + ")").put("value", text.substring(start, end)).put("style", "fact"));
            start = end;
        }
    }

    /** An argument's value as the card shows it; empty for no value. */
    private static String shown(Object value) {
        return value == null || JSONObject.NULL.equals(value) ? "" : clean(value instanceof String ? (String) value : value.toString());
    }

    /**
     * Why a tool of this risk may not run in a conversation of this permission mode, or null when
     * it may. A read-only conversation still reads from connected apps but changes nothing in them.
     */
    static String refusal(String mode, String risk, Connectors.App app) {
        return "readOnly".equals(mode) && !risk.equals("read")
                ? "This conversation is read-only; the " + app.name + " action was blocked. Nothing was run" : null;
    }

    /** {@code GMAIL_SEND_EMAIL} as "Send email": the tool name without its app prefix, in plain words. */
    static String action(Connectors.App app, String tool) {
        String words = tool.toUpperCase(Locale.ROOT);
        for (String prefix : new String[] {app.toolkit.toUpperCase(Locale.ROOT) + "_", app.toolkit.toUpperCase(Locale.ROOT).replace("_", "") + "_"})
            if (words.startsWith(prefix) && words.length() > prefix.length()) { words = words.substring(prefix.length()); break; }
        words = words.replace('_', ' ').trim().toLowerCase(Locale.ROOT);
        return words.isEmpty() ? tool : words.substring(0, 1).toUpperCase(Locale.ROOT) + words.substring(1);
    }

    private static String label(String key) {
        String words = key.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replace('_', ' ').trim().toLowerCase(Locale.ROOT);
        return words.isEmpty() ? key : words.substring(0, 1).toUpperCase(Locale.ROOT) + words.substring(1);
    }

    /**
     * Text as one line of plain characters: line breaks, other control characters and
     * direction overrides (which can reorder what is displayed) become spaces, runs of space collapse.
     */
    private static String clean(String value) {
        StringBuilder text = new StringBuilder();
        value.codePoints().forEach(point -> {
            boolean space = Character.isISOControl(point) || Character.isWhitespace(point) || Character.isSpaceChar(point)
                    || point >= 0x202A && point <= 0x202E || point >= 0x2066 && point <= 0x2069;
            if (!space) text.appendCodePoint(point);
            else if (text.length() > 0 && text.charAt(text.length() - 1) != ' ') text.append(' ');
        });
        return text.toString().trim();
    }

    /** At most {@code limit} UTF-16 units, as {@code PhoneConfirmation} counts them; a cut ends in an ellipsis. */
    private static String cap(String value, int limit) {
        if (value.length() <= limit) return value;
        int end = limit - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end).trim() + "…";
    }

    /** A refusal or failure after a card, with the note that the session's Apps were handed over while the card waited. */
    static String handedOver(String text, JSONObject note) {
        return note == null ? text : text + "\nhandedOver: " + note;
    }

    /** What the model reads when a connectors call fails: the stable code and what to do about it. */
    static String failure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof Connectors.Failure) return ((Connectors.Failure) cause).code + ": " + cause.getMessage();
        return "CONNECTOR_ERROR: The connector could not complete this right now";
    }
}
