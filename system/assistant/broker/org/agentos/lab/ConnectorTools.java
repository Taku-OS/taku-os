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
                "Find the tools of one connected app. Returns each tool's name, what it does, its risk (read, write or destructive) and its input schema."
                        + " Search with a few words for what you need, such as \"send email\" or \"list events\". Read the input schema before running a tool.",
                new JSONObject()
                        .put("app", new JSONObject().put("type", "string").put("maxLength", 40).put("description", "App id from list_apps, e.g. gmail"))
                        .put("query", new JSONObject().put("type", "string").put("maxLength", 200))));
        tools.put(tool("execute",
                "Run one tool of a connected app with the user's account. Read tools run at once."
                        + " A tool that creates, changes, sends or deletes something first shows the user a confirmation card with these exact arguments and runs only if they confirm;"
                        + " if they decline or ask for changes, do not retry unchanged. Never claim an action happened unless the result says successful.",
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
     * The confirmation card ({@code PhoneConfirmation} shape) for a tool that changes something:
     * the app and action as the title, then the arguments the tool will run with as facts.
     */
    static JSONObject card(Connectors.App app, String tool, String risk, JSONObject arguments) throws Exception {
        String action = action(app, tool);
        boolean destructive = risk.equals("destructive");
        // PhoneConfirmation shows at most 8 fields; a destructive action keeps one for its warning.
        int capacity = destructive ? 7 : 8;
        java.util.List<JSONObject> facts = new java.util.ArrayList<>();
        for (java.util.Iterator<String> keys = arguments.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = arguments.opt(key);
            String text = value == null || JSONObject.NULL.equals(value) ? "" : value instanceof String ? (String) value : value.toString();
            text = clean(text, 500);
            if (!text.isEmpty()) facts.add(new JSONObject().put("label", clean(label(key), 80)).put("value", text).put("style", "fact"));
        }
        JSONArray fields = new JSONArray();
        if (facts.isEmpty()) {
            fields.put(new JSONObject().put("label", "Action").put("value", action).put("style", "fact"));
        } else if (facts.size() <= capacity) {
            for (JSONObject fact : facts) fields.put(fact);
        } else {
            // The card says so when it cannot show everything the tool will run with.
            for (JSONObject fact : facts.subList(0, capacity - 1)) fields.put(fact);
            fields.put(new JSONObject().put("label", "More").put("value", (facts.size() - capacity + 1) + " more details are not shown").put("style", "notice"));
        }
        if (destructive) fields.put(new JSONObject().put("label", "Note").put("value", "This removes something and may not be reversible").put("style", "notice"));
        return new JSONObject().put("title", clean(app.name + ": " + action, 120))
                .put("summary", clean("Taku will do this in your " + app.name + " account.", 300))
                .put("fields", fields).put("confirmLabel", destructive ? "Delete" : "Confirm");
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

    private static String clean(String value, int limit) {
        StringBuilder text = new StringBuilder();
        value.codePoints().forEach(point -> text.appendCodePoint(Character.isISOControl(point) ? ' ' : point));
        String result = text.toString().trim();
        if (result.codePointCount(0, result.length()) <= limit) return result;
        return result.substring(0, result.offsetByCodePoints(0, limit - 1)) + "…";
    }

    /** What the model reads when a connectors call fails: the stable code and what to do about it. */
    static String failure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof Connectors.Failure) return ((Connectors.Failure) cause).code + ": " + cause.getMessage();
        return "CONNECTOR_ERROR: The connector could not complete this right now";
    }
}
