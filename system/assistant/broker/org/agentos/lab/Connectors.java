package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Connectors: the signed-in Taku account's connections to outside apps (Gmail, Slack, ...), served by
 * the Composio gateway in Taku Workers ({@code /integrations/composio}). The Connector page, the
 * open-access interface and the model's {@code taku_connectors} tools all go through {@link #control},
 * so they share one catalog, one state and one set of checks.
 *
 * No Composio key or service token is kept on the device. Every request carries the account's
 * short-lived access token from the assistant's token socket; the gateway takes the user from it.
 * What is stored here ({@code state.json}, owner-only) is the authorization page of a connection
 * the user started but has not finished, and the permissions the user chose for an app's tools.
 * It belongs to one Taku account: another account signing in starts from nothing. Beside it,
 * {@code threads.json} lists the conversations that ran a connected app's tool ({@link #recordUse}),
 * {@code events.json} holds how far this device has read the account's event queue ({@link #pull}),
 * and {@code reminders.json} each app's automatic reminders: whether they are off, the default
 * triggers this device switched on for them, what polling has seen and today's filtered counts.
 *
 * Gateway contract (Taku Workers, Composio gateway v1):
 * <ul>
 * <li>{@code GET v1/projection?refresh=manual}: {@code projection.revision} and
 *     {@code projection.items[]} of {@code connectionRef, toolkitSlug, status, authorityStatus, accountLabel}.</li>
 * <li>{@code POST v1/connections/link {toolkit, returnTo}}: {@code data.redirectUrl}. After the
 *     sign-in the gateway's callback sends the browser to {@code returnTo?status=success|failed&toolkit=&connectionRef=}.</li>
 * <li>{@code POST v1/projection/mutations {mutationId, expectedRevision, mutation: {type: "disconnect", connectionRef}}}.</li>
 * <li>{@code GET v1/tools?toolkit=}: {@code data.tools[]} of {@code slug, name, description, toolkit,
 *     risk (read, write, high_risk), inputParameters}; every tool of the toolkit, already filtered.</li>
 * <li>{@code POST v1/tools/execute {toolkit, toolSlug, connectionRef, arguments, confirm}}: {@code data} is the tool's answer.</li>
 * <li>{@code GET v1/triggers/types?toolkit=}: {@code data.triggers[]} of {@code slug, name, description, toolkit, config, recommended}:
 *     what the app can report. {@code GET v1/triggers}: {@code data.triggers[]} of {@code triggerId, triggerSlug,
 *     connectionRef, status, config}, the account's switched-on ones. {@code POST v1/triggers {connectionRef, triggerSlug, config}}
 *     switches one on (at most twenty an account); {@code DELETE v1/triggers/<triggerId>} switches it off.
 *     Disconnecting an app removes its triggers at the gateway.</li>
 * <li>{@code GET v1/events?after=<seq>&limit=}: {@code data.events[]} of {@code seq, eventId, connectionRef, toolkit, triggerSlug,
 *     eventType, payload, occurredAt, receivedAt}, oldest first, with {@code data.hasMore}; kept seven days.
 *     What an app reported has {@code eventType composio.trigger.message}. A payload above 12 KB arrives as
 *     {@code {truncated, originalBytes, preview}} instead: {@code preview} is the first 8,000 characters of its JSON text.
 *     {@code POST v1/events/ack {upToSeq}} marks them read.</li>
 * </ul>
 * Answers other than the projection are enveloped: {@code {ok, kind, data}} or {@code {ok: false, kind, error: {message, hint}}}.
 */
final class Connectors {
    static final String GATEWAY_PATH = "/integrations/composio";
    /**
     * Where the gateway's callback sends the browser after a sign-in. The gateway only accepts
     * targets on its allowlist; the assistant app receives this one and opens the Connector page.
     */
    static final String CALLBACK_URL = "taku-account://composio/callback";
    /** A started authorization can be reopened for this long (the gateway keeps its state for ten minutes); after it the app offers Connect again. */
    static final long PENDING_MS = 10 * 60_000L;
    private static final long TOOL_CACHE_MS = 10 * 60_000L;
    /** How long a tool call trusts the last list that showed its app connected before reading the gateway again. */
    static final long CONNECTED_CHECK_MS = 60_000L;
    private static final int CONNECT_TIMEOUT_MS = 10_000, READ_TIMEOUT_MS = 30_000, EXECUTE_TIMEOUT_MS = 90_000;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024, MAX_RESULT_CHARS = 200_000;

    static final class App {
        final String id, name, toolkit, category;
        /** Read-only apps never run a tool that changes anything (Google Ads can spend money). */
        final boolean readOnly;

        App(String id, String name, String toolkit, String category, boolean readOnly) {
            this.id = id; this.name = name; this.toolkit = toolkit; this.category = category; this.readOnly = readOnly;
        }
    }

    /**
     * The apps the gateway has a managed sign-in for, in the order the Connector page lists a
     * category. Ids are stable; toolkits are Composio's slugs.
     */
    static final List<App> CATALOG = List.of(
            app("gmail", "Gmail", "gmail", "communication"),
            app("slack", "Slack", "slack", "communication"),
            app("discord", "Discord", "discord", "communication"),
            app("zoom", "Zoom", "zoom", "communication"),
            app("google-meet", "Google Meet", "googlemeet", "communication"),
            app("notion", "Notion", "notion", "productivity"),
            app("google-calendar", "Google Calendar", "googlecalendar", "productivity"),
            app("google-docs", "Google Docs", "googledocs", "productivity"),
            app("google-sheets", "Google Sheets", "googlesheets", "productivity"),
            app("google-slides", "Google Slides", "googleslides", "productivity"),
            app("google-drive", "Google Drive", "googledrive", "productivity"),
            app("google-tasks", "Google Tasks", "googletasks", "productivity"),
            app("instagram", "Instagram", "instagram", "social"),
            app("reddit", "Reddit", "reddit", "social"),
            app("youtube", "YouTube", "youtube", "social"),
            app("figma", "Figma", "figma", "creative"),
            app("google-photos", "Google Photos", "googlephotos", "creative"),
            app("github", "GitHub", "github", "work"),
            new App("google-ads", "Google Ads", "googleads", "work", true));

    private static App app(String id, String name, String toolkit, String category) {
        return new App(id, name, toolkit, category, false);
    }

    /** A failure with a stable code for the page, the open-access caller and the model. */
    static final class Failure extends IOException {
        final String code;
        /** For a gateway answer: its HTTP status, its own error code and Cloudflare's request id, to find it in the gateway's logs. */
        int status;
        String gatewayCode = "", ray = "";

        Failure(String code, String message) {
            super(message);
            this.code = code;
        }

        /** {@code {status, code, ray}} of the gateway answer behind this failure; empty when there was none. */
        JSONObject gateway() throws org.json.JSONException {
            JSONObject gateway = new JSONObject();
            if (status != 0) gateway.put("status", status);
            if (!gatewayCode.isEmpty()) gateway.put("code", gatewayCode);
            if (!ray.isEmpty()) gateway.put("ray", ray);
            return gateway;
        }
    }

    /** A toolkit's tools as the gateway listed them. */
    private static final class Cached {
        final JSONArray tools;
        final long at;

        Cached(JSONArray tools, long at) {
            this.tools = tools; this.at = at;
        }
    }

    /** The apps the last list showed connected, each with its connection, for which account and when. */
    private static final class Checked {
        final String account;
        final long at;
        final Map<String, String> connections, labels;

        Checked(String account, long at, Map<String, String> connections, Map<String, String> labels) {
            this.account = account; this.at = at; this.connections = connections; this.labels = labels;
        }
    }

    interface Clock {
        long now();
    }

    private final String base;
    private final TakuProxyRelay.TokenSupplier tokens;
    private final File directory;
    private final Clock clock;
    private final Map<String, Cached> toolCache = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, Cached> triggerCache = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    /** Guards {@code state.json}; never held across a network request, so a slow tool does not block the page. */
    private final Object stateLock = new Object();
    private volatile Checked checked;
    /** The Feed side of automatic reminders ({@link FeedAgent}); none until {@link #attach}. */
    interface Reminders {
        /** {@code app}'s reminders were switched off, or it was disconnected: its cards and items go. */
        void forget(String account, String app);

        /** The Feed side of {@code connectors/feed}. */
        JSONObject status(String account) throws Exception;

        /**
         * The reply action {@code actionId} of {@code cardId} offers for {@code app} (its {@code reply-email}
         * intent as the card was published: {@code threadId}, {@code to}, {@code subject}, {@code text}),
         * with the card's {@code revision} and any recorded send {@code attempt}; {@code available:false}
         * with the attempt for a card that is gone; {@link Failure} {@code NO_REPLY} otherwise.
         */
        JSONObject replyTarget(String account, String cardId, String app, String actionId) throws Exception;

        /**
         * Records a send of the reply of {@code cardId} at {@code revision} ({@code begin}, {@code sent},
         * {@code unknown}, {@code failed}); {@code begin} fails with {@code REPLY_OUTCOME_UNKNOWN} or
         * {@code REPLY_ALREADY_SENT} when the card's reply must not be sent again.
         */
        void replyAttempt(String account, String cardId, String app, long revision, String step) throws Exception;

        /** The user says whether a send with no known outcome went out. */
        JSONObject resolveReply(String account, String cardId, long revision, boolean sent) throws Exception;

        /**
         * The user replied from {@code cardId} at {@code revision}: that revision goes, as when they mark
         * it done; false when the Feed could not be reached to take it down yet.
         */
        boolean replied(String account, String cardId, long revision) throws Exception;
    }

    /** The tool that replies in an app's thread, for the apps whose Feed cards may offer a reply ({@code reply-email}). */
    static final Map<String, String> REPLY_TOOLS = Map.of("gmail", "GMAIL_REPLY_TO_THREAD");
    static final int MAX_REPLY_CHARS = 4000, MAX_REPLY_CC = 10;

    private volatile Reminders reminders;
    /** Set when the connected apps changed (or at start), so automatic reminders are brought in line at once. */
    private volatile boolean reconcileSoon = true;
    private volatile java.util.Set<String> lastConnected = java.util.Set.of();
    /** As of the last {@link #reconcile}: each connected app whose reminders are on, with its connection's {@link Target#pin}. */
    private volatile Map<String, String> reminderSources = Map.of();

    Connectors(String workerBase, TakuProxyRelay.TokenSupplier tokens, File directory, Clock clock) {
        this.base = workerBase.replaceAll("/+$", "") + GATEWAY_PATH;
        this.tokens = tokens;
        this.directory = directory;
        this.clock = clock;
    }

    private static volatile Connectors shared;

    /** The device's connectors: Taku Workers, the assistant's token socket, {@code /data/local/agentos/connectors}. */
    static Connectors shared() {
        Connectors current = shared;
        if (current == null) {
            synchronized (Connectors.class) {
                current = shared;
                if (current == null) {
                    shared = current = new Connectors(TakuProxyRelay.DEFAULT_WORKER_BASE, TakuProxyRelay.socketTokens(),
                            new File("/data/local/agentos/connectors"), System::currentTimeMillis);
                }
            }
        }
        return current;
    }

    /**
     * {@code list [refresh]}, {@code connect id}, {@code disconnect id}, {@code tools id [query] [limit]},
     * {@code execute id tool arguments [confirmed] [target]}, {@code triggers id}, {@code trigger id trigger enabled [config]},
     * {@code reminders id enabled}, {@code feed}, {@code reply-target id cardId actionId},
     * {@code reply id cardId actionId confirmation text [cc]}, {@code reply-resolve id cardId revision sent}.
     * Failures are {@link Failure} with a code.
     */
    JSONObject control(JSONObject input) throws Exception {
        String action = input.optString("action", "list");
        switch (action) {
            case "list": return list().result;
            case "connect": return connect(find(input));
            case "disconnect": return disconnect(find(input));
            case "detail": return detail(find(input));
            case "permit": return permit(find(input), input.optString("risk"), input.optString("policy"));
            case "tools": return tools(find(input), input.optString("query"), input.optInt("limit", 20));
            case "triggers": return triggers(find(input));
            case "trigger": return trigger(find(input), text(input, "trigger", 160), input.optBoolean("enabled"), input.optJSONObject("config"));
            case "reminders": return setReminders(find(input), input.optBoolean("enabled", true));
            case "feed": return feedStatus();
            case "reply-target": return replyTarget(find(input), text(input, "cardId", 200), text(input, "actionId", 64));
            case "reply": return reply(find(input), text(input, "cardId", 200), text(input, "actionId", 64), text(input, "confirmation", 64),
                    text(input, "text", MAX_REPLY_CHARS), input.optJSONArray("cc"));
            case "reply-resolve": {
                Reminders feed = reminders;
                if (feed == null || !input.has("revision") || !input.has("sent")) throw new Failure("INVALID_ARGUMENT", "cardId, revision and sent are required");
                find(input);
                return feed.resolveReply(requireAccount(), text(input, "cardId", 200), input.getLong("revision"), input.getBoolean("sent"));
            }
            case "execute": {
                JSONObject arguments = input.optJSONObject("arguments");
                return execute(find(input), text(input, "tool", 160), arguments == null ? new JSONObject() : arguments,
                        input.optBoolean("confirmed"), input.optString("target"));
            }
            default: throw new Failure("UNSUPPORTED_CONNECTOR_ACTION", "Unknown connectors action");
        }
    }

    /**
     * What the reply sheet of action {@code actionId} of Feed card {@code cardId} shows: the recipient,
     * subject and suggested text as the card was published, the card's {@code revision}, any recorded
     * send {@code attempt} ({@code sending}, {@code unknown}, {@code sent}), and the
     * {@code confirmation} handle that {@link #reply} requires. The handle stands for the Taku account,
     * the app's connection, the card's revision and the action, so a Send confirmed on this sheet
     * cannot go to a recipient or thread it did not show.
     */
    private JSONObject replyTarget(App app, String cardId, String actionId) throws Exception {
        Reminders feed = reminders;
        if (REPLY_TOOLS.get(app.id) == null || feed == null) throw new Failure("NO_REPLY", app.name + " cards offer no reply");
        String account = requireAccount();
        JSONObject target = feed.replyTarget(account, cardId, app.id, actionId);
        JSONObject answer = new JSONObject().put("id", app.id).put("cardId", cardId).put("available", target.optBoolean("available"));
        if (target.has("attempt")) answer.put("attempt", target.getJSONObject("attempt"));
        if (!target.optBoolean("available")) return answer;
        String pin = target(app.id).pin;
        return answer.put("actionId", actionId).put("revision", target.getLong("revision")).put("to", target.getString("to"))
                .put("subject", target.getString("subject")).put("text", target.optString("text")).put("confirmation", confirmation(account, pin, cardId, target));
    }

    /** The handle of one reply as shown: account, connection, card, revision, action, thread, recipient and subject. */
    private static String confirmation(String account, String pin, String cardId, JSONObject target) {
        return sha256(String.join("\n", "reply", account, pin, cardId, String.valueOf(target.optLong("revision")), target.optString("actionId"),
                target.optString("threadId"), target.optString("to"), target.optString("subject")));
    }

    /**
     * Sends the user's reply from a Feed card: the thread, the recipient and the subject come from the
     * card as it was published ({@link Reminders#replyTarget}), never from the caller, who gives only
     * the text and any Cc with the {@code confirmation} of the sheet that showed it ({@link #replyTarget}).
     * A card replaced, an action changed, or another account or connection since then is
     * {@code CONFIRMATION_STALE}, and nothing is sent. The Taku app sends this only when the user taps
     * Send on its reply sheet, so the reply runs as confirmed, pinned to the connection the user saw;
     * agents reply through {@code execute}, where the conversation asks them.
     *
     * <p>Each send is recorded before it goes ({@link Reminders#replyAttempt}). One that was sent but
     * got no clear answer ({@code REPLY_OUTCOME_UNKNOWN}) blocks another send of the card until the
     * user says what happened ({@code reply-resolve}); one that was sent is never sent again. Taking
     * the card down afterwards is separate: a failure there does not make the sent reply a failure
     * ({@code cardRemoved:false}; the card goes at the next tend).
     */
    private JSONObject reply(App app, String cardId, String actionId, String confirmation, String text, JSONArray cc) throws Exception {
        String slug = REPLY_TOOLS.get(app.id);
        Reminders feed = reminders;
        if (slug == null || feed == null) throw new Failure("NO_REPLY", app.name + " cards offer no reply");
        String account = requireAccount();
        JSONArray copies = new JSONArray();
        for (int index = 0; cc != null && index < cc.length(); index++) {
            String address = cc.optString(index).trim();
            if (!email(address)) throw new Failure("INVALID_ARGUMENT", "Cc " + (index + 1) + " is not an email address");
            copies.put(address);
        }
        if (copies.length() > MAX_REPLY_CC) throw new Failure("INVALID_ARGUMENT", "At most " + MAX_REPLY_CC + " Cc addresses");
        JSONObject target = feed.replyTarget(account, cardId, app.id, actionId);
        if (!target.optBoolean("available")) throw new Failure("NO_REPLY", "This card no longer offers a reply");
        String pin = target(app.id).pin;
        if (!confirmation(account, pin, cardId, target).equals(confirmation))
            throw new Failure("CONFIRMATION_STALE", "The card, its reply, the Taku account or the " + app.name + " connection changed after the reply was shown. Nothing was sent; review it again");
        long revision = target.getLong("revision");
        JSONObject arguments = new JSONObject().put("thread_id", target.getString("threadId")).put("recipient_email", target.getString("to"))
                .put("message_body", text).put("is_html", false);
        if (copies.length() > 0) arguments.put("cc", copies);
        feed.replyAttempt(account, cardId, app.id, revision, "begin");
        JSONObject result;
        try {
            result = execute(app, slug, arguments, true, pin);
        } catch (Failure failure) {
            if (failure.code.equals("RESULT_TOO_LARGE")) {
                result = new JSONObject().put("successful", true);
            } else if (failure.code.equals("OUTCOME_UNKNOWN")) {
                settle(feed, account, cardId, app.id, revision, "unknown");
                throw new Failure("REPLY_OUTCOME_UNKNOWN", app.name + " may or may not have sent the reply. Check the sent mail before sending again");
            } else {
                // Refused before anything was sent (not connected, the connection changed, signed out, offline, blocked).
                settle(feed, account, cardId, app.id, revision, "failed");
                throw failure;
            }
        } catch (Exception unexpected) {
            settle(feed, account, cardId, app.id, revision, "unknown");
            throw new Failure("REPLY_OUTCOME_UNKNOWN", app.name + " may or may not have sent the reply. Check the sent mail before sending again");
        }
        if (!result.optBoolean("successful")) {
            settle(feed, account, cardId, app.id, revision, "failed");
            throw new Failure("REPLY_FAILED", app.name + " did not send the reply" + (result.has("error") ? ": " + clipped(result.optString("error"), 200) : ""));
        }
        settle(feed, account, cardId, app.id, revision, "sent");
        boolean removed;
        try {
            removed = feed.replied(account, cardId, revision);
        } catch (Exception cleanup) {
            // The reply went; only the card's withdrawal is late, and the next tend retries it.
            removed = false;
            System.err.println("Replied card not withdrawn yet: " + cleanup.getMessage());
        }
        return new JSONObject().put("sent", true).put("id", app.id).put("cardId", cardId).put("revision", revision)
                .put("to", target.getString("to")).put("cc", copies).put("cardRemoved", removed);
    }

    /** Records how a send ended; a record that cannot be written leaves the send blocked as unknown, never open. */
    private static void settle(Reminders feed, String account, String cardId, String app, long revision, String step) {
        try {
            feed.replyAttempt(account, cardId, app, revision, step);
        } catch (Exception unwritable) {
            System.err.println("Reply attempt not recorded: " + unwritable.getMessage());
        }
    }

    /** One email address as a person types it: no spaces, one @, a dot in the domain. */
    static boolean email(String value) {
        return value != null && value.length() <= 254 && value.matches("[^\\s@<>\",;]+@[^\\s@<>\",;]+\\.[^\\s@<>\",;]+");
    }

    /**
     * Whether automatic reminders can follow {@code app} at all (its default triggers or a poll). An
     * app with nothing to follow reports {@code reminders:false} whatever its switch says, with
     * {@code remindersSource:"none"}, so a reader needs no second check of the source.
     */
    static boolean followed(App app) {
        return DEFAULT_TRIGGERS.containsKey(app.id) || POLLS.containsKey(app.id);
    }

    static App find(String id) {
        for (App app : CATALOG) if (app.id.equals(id)) return app;
        return null;
    }

    private static App find(JSONObject input) throws Failure {
        App app = find(input.optString("id"));
        if (app == null) throw new Failure("UNKNOWN_CONNECTOR", "This app is not in the connector list");
        return app;
    }

    private static String text(JSONObject input, String key, int max) throws Failure {
        Object value = input.opt(key);
        if (!(value instanceof String) || ((String) value).isBlank() || ((String) value).length() > max)
            throw new Failure("INVALID_ARGUMENT", "Missing or invalid " + key);
        return ((String) value).trim();
    }

    /** A list answer, and the gateway failure behind it when the connections could not be read fresh. */
    private static final class Listing {
        final JSONObject result;
        /** Null when the gateway answered the refresh. */
        final Failure failure;
        /** False when no connections could be read at all: every app shows as available, which may be wrong. */
        final boolean known;
        /** App id to its connection, for the connected apps. */
        final Map<String, String> connections;

        Listing(JSONObject result, Failure failure, boolean known, Map<String, String> connections) {
            this.result = result; this.failure = failure; this.known = known; this.connections = connections;
        }
    }

    /** Only an explicit items array can establish that the gateway has no connections. */
    private JSONObject readProjection(boolean refresh) throws Exception {
        String path = refresh ? "/v1/projection?refresh=manual" : "/v1/projection";
        GatewayResponse response = requestWithMetadata("GET", path, null, READ_TIMEOUT_MS, false);
        JSONObject projection = response.body().optJSONObject("projection");
        if (projection == null || projection.optJSONArray("items") == null) {
            Failure failure = new Failure("GATEWAY_INVALID_RESPONSE", "The connector service answered without a connection list");
            failure.status = response.status();
            failure.ray = response.ray();
            throw failure;
        }
        return projection;
    }

    /**
     * Every catalog app with its state: {@code connected}, {@code authorizing} (the user started a
     * sign-in that has not finished, or the connection needs signing in again) or {@code available}.
     * Signed out, the list still answers with {@code signedIn: false} and nothing connected.
     *
     * A gateway that fails does not take the catalog away either. The answer then carries the
     * failure's {@code code} and {@code gateway: {status, code, ray}}; the states come from the
     * gateway's last stored connections ({@code stale: true}) or, when those cannot be read
     * either, are unknown ({@code statesKnown: false}, every app {@code available}).
     */
    private Listing list() throws Exception {
        JSONObject projection = null;
        String signInCode = null;
        Failure failed = null;
        String account = account();
        try {
            projection = readProjection(true);
        } catch (Failure failure) {
            if (failure.code.equals("SIGN_IN_REQUIRED") || failure.code.equals("ACCOUNT_SETUP_REQUIRED")) signInCode = failure.code;
            else {
                failed = failure;
                // The refresh asks Composio; the stored connections may still be readable without it.
                if (!failure.code.equals("OFFLINE")) try {
                    projection = readProjection(false);
                } catch (Failure alsoFailed) {
                    // Nothing is known about the connections right now.
                }
            }
        }
        Map<String, JSONObject> connected = new LinkedHashMap<>(), attention = new LinkedHashMap<>();
        JSONArray items = projection == null ? null : projection.optJSONArray("items");
        for (int index = 0; items != null && index < items.length(); index++) {
            JSONObject item = items.optJSONObject(index);
            if (item == null) continue;
            String toolkit = item.optString("toolkitSlug").toLowerCase(Locale.ROOT);
            String status = item.optString("status");
            // A connection the gateway no longer holds (disconnected, removed) is not one to sign in to again.
            if (item.optString("authorityStatus").equals("INACTIVE")) continue;
            if (status.equals("connected")) connected.putIfAbsent(toolkit, item);
            else if (status.equals("needs_attention")) attention.putIfAbsent(toolkit, item);
        }
        JSONArray apps = new JSONArray();
        Map<String, String> connections = new java.util.HashMap<>(), labels = new java.util.HashMap<>();
        synchronized (stateLock) {
        // Signed out, nothing stored is shown: it may be another account's.
        JSONObject state = readState(projection == null ? null : account);
        JSONObject pending = state.getJSONObject("pending");
        JSONArray remindersOff = projection == null || account == null ? new JSONArray() : readReminders(account).getJSONArray("off");
        boolean changed = false;
        long now = clock.now();
        for (App app : CATALOG) {
            JSONObject entry = new JSONObject().put("id", app.id).put("name", app.name).put("category", app.category).put("readOnly", app.readOnly)
                    .put("remindersSource", DEFAULT_TRIGGERS.containsKey(app.id) ? "triggers" : POLLS.containsKey(app.id) ? "polling" : "none");
            JSONObject started = pending.optJSONObject(app.id);
            if (started != null && (connected.containsKey(app.toolkit) || now - started.optLong("at") > PENDING_MS)) {
                pending.remove(app.id);
                started = null;
                changed = true;
            }
            if (connected.containsKey(app.toolkit)) {
                entry.put("state", "connected").put("reminders", followed(app) && !contains(remindersOff, app.id));
                connections.put(app.id, connected.get(app.toolkit).optString("connectionRef"));
                String label = connected.get(app.toolkit).optString("accountLabel");
                if (!label.isEmpty()) {
                    entry.put("accountLabel", label);
                    labels.put(app.id, label);
                }
            } else if (started != null) {
                entry.put("state", "authorizing");
            } else if (attention.containsKey(app.toolkit)) {
                // An expired or revoked connection: the user signs in again.
                entry.put("state", "authorizing").put("needsAttention", true);
            } else {
                entry.put("state", "available");
            }
            apps.put(entry);
        }
        if (changed) writeState(state);
        }
        checked = projection == null || account == null || failed != null ? null : new Checked(account, clock.now(), connections, labels);
        if (projection != null && !connections.keySet().equals(lastConnected)) {
            lastConnected = new java.util.HashSet<>(connections.keySet());
            reconcileSoon = true;
        }
        JSONObject result = new JSONObject().put("signedIn", signInCode == null).put("apps", apps);
        if (signInCode != null) result.put("code", signInCode);
        if (failed != null) {
            result.put("code", failed.code).put("gateway", failed.gateway());
            if (projection != null) result.put("stale", true);
            else result.put("statesKnown", false);
        }
        return new Listing(result, failed, projection != null || failed == null, connections);
    }

    /**
     * Starts (or resumes) connecting: the answer carries {@code authorizeUrl} to open in the
     * browser, and the app shows as {@code authorizing} until the gateway reports it connected.
     */
    private JSONObject connect(App app) throws Exception {
        String account = requireAccount();
        long now = clock.now();
        JSONObject started;
        synchronized (stateLock) {
            started = readState(account).getJSONObject("pending").optJSONObject(app.id);
        }
        if (started == null || now - started.optLong("at") > PENDING_MS) {
            JSONObject link = data(request("POST", "/v1/connections/link",
                    new JSONObject().put("toolkit", app.toolkit).put("returnTo", CALLBACK_URL), READ_TIMEOUT_MS));
            String url = link.optString("redirectUrl");
            if (!url.startsWith("https://")) throw new Failure("GATEWAY_INVALID_RESPONSE", "The connector service answered without an authorization page");
            started = new JSONObject().put("url", url).put("at", now);
            synchronized (stateLock) {
                JSONObject state = readState(account);
                state.getJSONObject("pending").put(app.id, started);
                writeState(state);
            }
        }
        return new JSONObject().put("id", app.id).put("state", "authorizing").put("authorizeUrl", started.getString("url"));
    }

    /** Removes the account's connections to the app and forgets a started sign-in. */
    private JSONObject disconnect(App app) throws Exception {
        String account = requireAccount();
        checked = null;
        synchronized (stateLock) {
            JSONObject state = readState(account);
            state.getJSONObject("pending").remove(app.id);
            writeState(state);
        }
        // A stale revision means another device changed the projection; read it again once.
        for (int attempt = 0; ; attempt++) {
            JSONObject projection = readProjection(true);
            JSONArray items = projection.getJSONArray("items");
            String ref = null;
            for (int index = 0; index < items.length(); index++) {
                JSONObject item = items.optJSONObject(index);
                if (item != null && app.toolkit.equals(item.optString("toolkitSlug").toLowerCase(Locale.ROOT))
                        && !item.optString("status").equals("deleted") && !item.optString("status").equals("disabled")
                        && !item.optString("authorityStatus").equals("INACTIVE")) {
                    ref = item.optString("connectionRef");
                    break;
                }
            }
            if (ref == null || ref.isEmpty()) break;
            try {
                request("POST", "/v1/projection/mutations", new JSONObject()
                        .put("mutationId", "disconnect:" + UUID.randomUUID())
                        .put("expectedRevision", projection.optInt("revision"))
                        .put("mutation", new JSONObject().put("type", "disconnect").put("connectionRef", ref)), READ_TIMEOUT_MS);
            } catch (Failure failure) {
                if (!failure.code.equals("STALE")) throw failure;
            }
            // One pass per connection of the app, plus a few stale-revision retries.
            if (attempt >= 8) throw new Failure("GATEWAY_ERROR", "The connection could not be removed");
        }
        checked = null;
        // The gateway removed the connection's triggers; its cards go too.
        synchronized (stateLock) {
            JSONObject state = readReminders(account);
            state.getJSONObject("created").remove(app.id);
            state.getJSONObject("polls").remove(app.id);
            writeReminders(state);
        }
        Reminders hooks = reminders;
        if (hooks != null) hooks.forget(account, app.id);
        return new JSONObject().put("id", app.id).put("state", "available");
    }

    /** The kinds of tool the gateway tells apart, mildest first; permissions are chosen per kind. */
    static final List<String> RISKS = List.of("read", "write", "high_risk");

    /**
     * What the user may choose for an app's tools of one kind: {@code allow} (run without asking),
     * {@code ask} (the user confirms each run) or {@code block}. Tools that send, publish or delete
     * can never run unasked, and a read-only app's changes stay blocked.
     */
    static List<String> choices(App app, String risk) {
        if (app.readOnly && !risk.equals("read")) return List.of("block");
        return risk.equals("high_risk") ? List.of("ask", "block") : List.of("allow", "ask", "block");
    }

    /** Reads run; changes ask. */
    private static String standard(App app, String risk) {
        return app.readOnly && !risk.equals("read") ? "block" : risk.equals("read") ? "allow" : "ask";
    }

    /** The account's permission for the app's tools of this kind; anything unreadable is the standard one. */
    private String policy(App app, String risk, String account) throws Exception {
        JSONObject chosen;
        synchronized (stateLock) {
            chosen = readState(account).getJSONObject("permissions").optJSONObject(app.id);
        }
        String policy = chosen == null ? "" : chosen.optString(risk);
        return choices(app, risk).contains(policy) ? policy : standard(app, risk);
    }

    private JSONObject permissions(App app, String account) throws Exception {
        JSONObject permissions = new JSONObject();
        for (String risk : RISKS) permissions.put(risk, policy(app, risk, account));
        return permissions;
    }

    /**
     * One app as its sheet on the Connector page shows it: the permissions and what may be chosen
     * for each kind of tool, and, once connected, every tool the gateway offers with its kind.
     * A tool list that cannot be read leaves {@code toolsCode} instead of failing the answer.
     */
    private JSONObject detail(App app) throws Exception {
        String account = requireAccount();
        JSONObject options = new JSONObject();
        for (String risk : RISKS) options.put(risk, new JSONArray(choices(app, risk)));
        JSONObject detail = new JSONObject().put("id", app.id).put("readOnly", app.readOnly)
                .put("permissions", permissions(app, account)).put("options", options);
        try {
            requireConnected(app);
        } catch (Failure failure) {
            if (!failure.code.equals("NOT_CONNECTED")) detail.put("toolsCode", failure.code);
            return detail.put("connected", false);
        }
        detail.put("connected", true);
        try {
            JSONArray all = catalog(app), tools = new JSONArray();
            JSONObject counts = new JSONObject();
            for (String risk : RISKS) counts.put(risk, 0);
            for (int index = 0; index < all.length(); index++) {
                JSONObject tool = all.getJSONObject(index);
                String risk = risk(tool);
                counts.put(risk, counts.getInt(risk) + 1);
                tools.put(new JSONObject().put("tool", tool.optString("slug")).put("name", tool.optString("name")).put("risk", risk));
            }
            detail.put("tools", tools).put("counts", counts);
        } catch (Failure failure) {
            detail.put("toolsCode", failure.code);
        }
        return detail;
    }

    /** Sets the permission for the app's tools of one kind. */
    private JSONObject permit(App app, String risk, String policy) throws Exception {
        String account = requireAccount();
        if (!RISKS.contains(risk)) throw new Failure("INVALID_ARGUMENT", "risk is read, write or high_risk");
        if (!choices(app, risk).contains(policy))
            throw new Failure("INVALID_ARGUMENT", "This permission cannot be chosen for " + app.name + "'s " + risk + " tools; choose one of " + choices(app, risk));
        synchronized (stateLock) {
            JSONObject state = readState(account);
            JSONObject permissions = state.getJSONObject("permissions");
            JSONObject chosen = permissions.optJSONObject(app.id);
            if (chosen == null) permissions.put(app.id, chosen = new JSONObject());
            chosen.put(risk, policy);
            writeState(state);
        }
        return new JSONObject().put("id", app.id).put("permissions", permissions(app, account));
    }

    /**
     * The connected app's tools that match {@code query}: slug, name, description, risk and input
     * schema. The gateway lists a toolkit whole, so the words of the query are matched here, the
     * tools matching most of them first.
     */
    private JSONObject tools(App app, String query, int limit) throws Exception {
        requireConnected(app);
        JSONObject permissions = permissions(app, requireAccount());
        JSONArray all = catalog(app);
        String[] words = query.toLowerCase(Locale.ROOT).trim().split("[^\\p{L}\\p{N}]+");
        List<JSONObject> matches = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (int index = 0; index < all.length(); index++) {
            JSONObject tool = all.getJSONObject(index);
            String risk = risk(tool);
            // A tool the user blocked is not offered.
            if (permissions.getString(risk).equals("block")) continue;
            String text = (tool.optString("slug").replace('_', ' ') + " " + tool.optString("name") + " " + tool.optString("description")).toLowerCase(Locale.ROOT);
            int score = 0;
            for (String word : words) if (!word.isEmpty() && text.contains(word)) score++;
            if (score == 0 && !query.isBlank()) continue;
            // Stable insertion keeps the gateway's order among tools that match equally.
            int at = matches.size();
            while (at > 0 && scores.get(at - 1) < score) at--;
            matches.add(at, tool);
            scores.add(at, score);
        }
        JSONArray result = new JSONArray();
        for (JSONObject tool : matches.subList(0, Math.min(matches.size(), Math.max(1, Math.min(limit, 50)))))
            result.put(new JSONObject().put("tool", tool.optString("slug")).put("name", tool.optString("name"))
                    .put("description", tool.optString("description")).put("risk", risk(tool))
                    .put("permission", permissions.getString(risk(tool)))
                    .put("input", tool.opt("inputParameters") == null ? new JSONObject() : tool.opt("inputParameters")));
        return new JSONObject().put("id", app.id).put("tools", result).put("total", matches.size());
    }

    /**
     * Runs one tool of a connected app. A tool that changes something ({@code write} or
     * {@code high_risk}) runs only when {@code confirmed}: the caller showed the user the action
     * and they agreed. Unconfirmed, the answer is {@code CONFIRMATION_REQUIRED}. The gateway asks
     * the same of {@code high_risk} tools; the device asks it of every change.
     *
     * {@code target} is the {@link Target#pin} the user's confirmation was given for; a run for
     * another Taku account or another connection of the app is refused ({@code CONNECTION_CHANGED}).
     */
    private JSONObject execute(App app, String slug, JSONObject arguments, boolean confirmed, String target) throws Exception {
        if (!slug.matches("[A-Za-z0-9_]{2,160}")) throw new Failure("INVALID_ARGUMENT", "Invalid tool");
        String connection = requireConnected(app);
        JSONObject tool = tool(app, slug);
        String risk = risk(tool);
        String account = requireAccount();
        if (!target.isEmpty() && !target.equals(pin(account, connection)))
            throw new Failure("CONNECTION_CHANGED", "The Taku account or the " + app.name + " connection changed after the user was asked. Nothing was run; ask again");
        String policy = policy(app, risk, account);
        if (policy.equals("block")) throw blocked(app, risk);
        if (policy.equals("ask") && !confirmed) throw new Failure("CONFIRMATION_REQUIRED", "The user must confirm this " + app.name + " action first");
        JSONObject body = new JSONObject().put("toolkit", app.toolkit).put("toolSlug", tool.getString("slug"))
                .put("connectionRef", connection).put("arguments", arguments);
        // The gateway asks for the user's word on high-risk tools; it is given only when the user gave it.
        if (confirmed && !risk.equals("read")) body.put("confirm", true);
        JSONObject response;
        try {
            response = request("POST", "/v1/tools/execute", body, EXECUTE_TIMEOUT_MS, !risk.equals("read"));
        } catch (Failure failure) {
            // The gateway knows better than the last list: read the connections again next time.
            if (failure.code.equals("NOT_CONNECTED") || failure.code.equals("SIGN_IN_REQUIRED")) checked = null;
            throw failure;
        }
        // data is the tool's own answer: {successful, data, error} from Composio.
        Object answer = response.opt("data");
        JSONObject payload = answer instanceof JSONObject ? (JSONObject) answer : new JSONObject();
        boolean failed = payload.has("error") && !payload.isNull("error") && !String.valueOf(payload.opt("error")).isEmpty();
        JSONObject result = new JSONObject().put("id", app.id).put("tool", tool.getString("slug")).put("risk", risk)
                .put("successful", payload.optBoolean("successful", !failed));
        Object data = payload.has("data") ? payload.opt("data") : answer;
        String rendered = data == null || JSONObject.NULL.equals(data) ? "" : data.toString();
        if (rendered.length() > MAX_RESULT_CHARS) result.put("data", rendered.substring(0, MAX_RESULT_CHARS)).put("truncated", true);
        else if (!rendered.isEmpty()) result.put("data", data);
        if (failed) result.put("error", String.valueOf(payload.opt("error")));
        return result;
    }

    /** The gateway switches on at most this many triggers for one account. */
    static final int MAX_TRIGGERS = 20;

    /**
     * What a connected app can report to Taku when it happens there (a new email, a direct message):
     * each trigger with its name, whether it is switched on for the app's connection, and
     * {@code recommended} for the few the gateway suggests. {@code requires} names the settings a
     * trigger cannot be switched on without; {@code config} is what a switched-on one was given;
     * {@code default} marks the triggers automatic reminders switch on for the app ({@link #DEFAULT_TRIGGERS}).
     * {@code enabledTotal} counts the account's switched-on triggers across apps, out of {@code limit}.
     */
    private JSONObject triggers(App app) throws Exception {
        String account = requireAccount(), connection = requireConnected(app);
        JSONArray types = triggerTypes(app), active = activeTriggers(account);
        List<JSONObject> rows = new ArrayList<>();
        int recommended = 0;
        for (int index = 0; index < types.length(); index++) {
            JSONObject type = types.getJSONObject(index);
            String slug = type.optString("slug");
            JSONObject row = new JSONObject().put("trigger", slug).put("name", clipped(type.optString("name", slug), 120))
                    .put("description", clipped(type.optString("description"), 400)).put("recommended", type.optBoolean("recommended"))
                    .put("default", defaultTrigger(app, slug) != null);
            JSONObject on = null;
            for (int at = 0; at < active.length() && on == null; at++) if (matches(active.getJSONObject(at), connection, slug)) on = active.getJSONObject(at);
            row.put("enabled", on != null);
            if (on != null && on.optJSONObject("config") != null && on.optJSONObject("config").length() > 0) row.put("config", on.optJSONObject("config"));
            JSONObject config = type.optJSONObject("config");
            JSONArray required = config == null ? null : config.optJSONArray("required");
            if (required != null && required.length() > 0) row.put("requires", required);
            // The gateway's suggestions first, each group in the gateway's order.
            if (type.optBoolean("recommended")) rows.add(recommended++, row);
            else rows.add(row);
        }
        return new JSONObject().put("id", app.id).put("triggers", new JSONArray(rows)).put("enabledTotal", active.length()).put("limit", MAX_TRIGGERS);
    }

    /**
     * Switches one trigger of a connected app on or off for the account. On, the gateway starts
     * queueing the app's events of that kind, which {@link #pull} reads; {@code config} carries the
     * settings the trigger asks for, when it asks for any. Off removes it at the gateway, and
     * switching off one that is not on changes nothing.
     */
    private JSONObject trigger(App app, String slug, boolean enabled, JSONObject config) throws Exception {
        if (!slug.matches("[A-Za-z0-9_]{2,160}")) throw new Failure("INVALID_ARGUMENT", "Invalid trigger");
        String account = requireAccount(), connection = requireConnected(app);
        String trigger = triggerType(app, slug).getString("slug");
        if (enabled) {
            JSONObject body = new JSONObject().put("connectionRef", connection).put("triggerSlug", trigger);
            if (config != null && config.length() > 0) body.put("config", config);
            try {
                request("POST", "/v1/triggers", body, READ_TIMEOUT_MS);
            } catch (Failure failure) {
                if (failure.code.equals("NOT_CONNECTED")) checked = null;
                throw failure;
            }
            expect(account, 1);
        } else {
            JSONArray active = activeTriggers(account);
            int left = active.length();
            for (int index = 0; index < active.length(); index++) {
                JSONObject instance = active.getJSONObject(index);
                if (!matches(instance, connection, trigger)) continue;
                try {
                    request("DELETE", "/v1/triggers/" + encode(instance.optString("triggerId")), null, READ_TIMEOUT_MS);
                } catch (Failure failure) {
                    // Already gone: another device, or the app's own settings, removed it first.
                    if (!failure.code.equals("TRIGGER_NOT_FOUND")) throw failure;
                }
                left--;
            }
            expect(account, left);
        }
        return new JSONObject().put("id", app.id).put("trigger", trigger).put("enabled", enabled);
    }

    private static boolean matches(JSONObject instance, String connection, String slug) {
        return connection.equals(instance.optString("connectionRef")) && slug.equalsIgnoreCase(instance.optString("triggerSlug"));
    }

    /** The account's switched-on triggers across its apps, as the gateway lists them now. */
    private JSONArray activeTriggers(String account) throws Exception {
        JSONArray listed = data(request("GET", "/v1/triggers", null, READ_TIMEOUT_MS)).optJSONArray("triggers");
        JSONArray active = new JSONArray();
        for (int index = 0; listed != null && index < listed.length(); index++) {
            JSONObject instance = listed.optJSONObject(index);
            if (instance != null && !instance.optString("triggerId").isEmpty() && !instance.optString("status").equals("disabled")) active.put(instance);
        }
        expect(account, active.length());
        return active;
    }

    /** The app's triggers as the gateway lists them for its toolkit; kept for ten minutes, as the gateway keeps them. */
    private JSONArray triggerTypes(App app) throws Exception {
        Cached cached = triggerCache.get(app.toolkit);
        if (cached != null && clock.now() - cached.at < TOOL_CACHE_MS) return cached.tools;
        JSONArray listed = data(request("GET", "/v1/triggers/types?toolkit=" + encode(app.toolkit), null, READ_TIMEOUT_MS)).optJSONArray("triggers");
        JSONArray types = new JSONArray();
        for (int index = 0; listed != null && index < listed.length(); index++) {
            JSONObject type = listed.optJSONObject(index);
            if (type == null || !type.optString("slug").matches("[A-Za-z0-9_]{2,160}") || !app.toolkit.equals(type.optString("toolkit", app.toolkit).toLowerCase(Locale.ROOT))) continue;
            types.put(type);
        }
        triggerCache.put(app.toolkit, new Cached(types, clock.now()));
        return types;
    }

    /** A trigger belongs to an app when the gateway lists it for the app's toolkit. */
    private JSONObject triggerType(App app, String slug) throws Exception {
        JSONArray types = triggerTypes(app);
        for (int index = 0; index < types.length(); index++)
            if (types.getJSONObject(index).optString("slug").equalsIgnoreCase(slug)) return types.getJSONObject(index);
        throw new Failure("TRIGGER_NOT_FOUND", app.name + " has no trigger named " + slug.toUpperCase(Locale.ROOT) + ". List its triggers first");
    }

    private static String clipped(String value, int max) {
        String plain = value.replaceAll("\\p{Cntrl}+", " ").trim();
        return plain.length() <= max ? plain : plain.substring(0, max - 1) + "…";
    }

    /** Takes one event of the account's queue. Returning means it is dealt with; throwing has it offered again later. */
    interface EventSink {
        void accept(JSONObject event) throws Exception;
    }

    private static final int EVENT_PAGE = 50, EVENT_PAGES = 4;

    /**
     * Reads the events the gateway queued for the account since this device last read, oldest
     * first, and hands each to {@code sink} as {@code app, appName, trigger, eventId, eventType,
     * occurredAt, receivedAt} (times in milliseconds) and the app's own {@code payload}. How far
     * the device has read is stored after every page, then acknowledged to the gateway, so an event
     * is handed on again only when the sink refused it or the device stopped in between; the sink
     * tells repeats apart by {@code eventId}. An event of an app that is no longer connected, or of
     * a connection other than the app's present one, is passed over, and so is anything that is not
     * an app's report ({@code composio.trigger.message}), such as the notice that a trigger was
     * disabled, after which the account's triggers are listed again. A payload the gateway cut for
     * its size is handed on as the few plain fields still readable in what is left of it
     * ({@link #recovered}), with {@code payloadTruncated}.
     *
     * Before the sink, an event of an app whose automatic reminders are off is passed over, and an
     * event with a code, an account-security notice or private text ({@link ConnectorSafety}) is
     * dropped and only counted.
     *
     * At most {@value #EVENT_PAGES} pages are read at a time; the rest waits for the next call.
     *
     * @return how many events were handed on
     */
    int pull(EventSink sink) throws Exception {
        String account = account();
        if (account == null) return 0;
        long cursor, acked;
        synchronized (stateLock) {
            JSONObject state = readEvents(account);
            cursor = state.optLong("cursor");
            acked = state.optLong("acked");
        }
        Map<String, String> connections = null;
        Exception refused = null;
        int handed = 0;
        boolean triggersChanged = false;
        for (int page = 0; page < EVENT_PAGES && refused == null; page++) {
            JSONObject data = data(request("GET", "/v1/events?after=" + cursor + "&limit=" + EVENT_PAGE, null, READ_TIMEOUT_MS));
            // The answer is for whoever is signed in now; a position is never carried from one account to another.
            if (!account.equals(account())) return handed;
            JSONArray events = data.optJSONArray("events");
            long reached = cursor;
            for (int index = 0; events != null && index < events.length() && refused == null; index++) {
                JSONObject event = events.optJSONObject(index);
                long seq = event == null ? 0 : event.optLong("seq");
                if (seq <= reached) continue;
                App app = byToolkit(event.optString("toolkit"));
                String type = event.optString("eventType");
                if (!type.isEmpty() && !type.equals(EVENT_MESSAGE)) {
                    if (type.contains("trigger")) triggersChanged = true;
                } else if (app != null && !event.optString("eventId").isEmpty()) {
                    if (connections == null) connections = connections();
                    if (event.optString("connectionRef").equals(connections.get(app.id))) try {
                        JSONObject report = new JSONObject().put("app", app.id).put("appName", app.name)
                                .put("trigger", bounded(event.optString("triggerSlug"))).put("eventId", event.optString("eventId"))
                                .put("eventType", bounded(type))
                                .put("occurredAt", millis(event.optString("occurredAt"))).put("receivedAt", millis(event.optString("receivedAt")));
                        Object payload = event.opt("payload");
                        if (payload instanceof JSONObject cut && cut.optBoolean("truncated") && cut.length() <= 3 && (cut.has("preview") || cut.has("reason")))
                            report.put("payload", recovered(cut.optString("preview"))).put("payloadTruncated", true);
                        else report.put("payload", payload);
                        if (deliver(account, app, report, sink)) handed++;
                    } catch (Exception later) {
                        refused = later;
                        break;
                    }
                }
                reached = seq;
            }
            if (reached == cursor) break;
            cursor = reached;
            storeEvents(account, cursor, acked);
            if (!data.optBoolean("hasMore")) break;
        }
        if (handed > 0) expect(account, 1);
        if (triggersChanged) try {
            activeTriggers(account);
        } catch (Exception unknown) {
            // The count only sets how often the queue is read; the next list corrects it.
        }
        if (cursor > acked) {
            request("POST", "/v1/events/ack", new JSONObject().put("upToSeq", cursor), READ_TIMEOUT_MS);
            storeEvents(account, cursor, cursor);
        }
        if (refused != null) throw refused;
        return handed;
    }

    /** What an app reported; the queue also carries notices about the triggers themselves. */
    private static final String EVENT_MESSAGE = "composio.trigger.message";
    /** Plain fields worth reading out of a cut payload: the IDs and the few lines a card or a digest shows. Names that also occur nested are left out. */
    private static final String[] RECOVERABLE = {"thread_id", "threadId", "message_id", "messageId", "subject", "sender", "snippet",
            "channel", "channel_id", "user_name", "event_id", "summary", "start_time", "end_time", "html_link", "htmlLink"};

    /**
     * The plain fields still readable at the start of a payload the gateway cut for its size
     * ({@code preview}: the first 8,000 characters of the payload's JSON text). Only complete
     * string values of the names in {@link #RECOVERABLE} and Gmail's {@code label_ids} are taken,
     * each from its first occurrence; whatever was cut off is simply absent.
     */
    static JSONObject recovered(String preview) {
        JSONObject found = new JSONObject();
        for (String name : RECOVERABLE) {
            java.util.regex.Matcher match = java.util.regex.Pattern.compile("\"" + name + "\"\\s*:\\s*(\"(?:[^\"\\\\]|\\\\.)*\")").matcher(preview);
            if (!match.find()) continue;
            try {
                Object value = new org.json.JSONTokener(match.group(1)).nextValue();
                if (value instanceof String text && !text.isEmpty()) found.put(name, text);
            } catch (Exception malformed) {
                // Not a string after all.
            }
        }
        java.util.regex.Matcher labels = java.util.regex.Pattern.compile("\"label_ids\"\\s*:\\s*(\\[[^\\[\\]{}]*\\])").matcher(preview);
        if (labels.find()) try {
            found.put("label_ids", new JSONArray(labels.group(1)));
        } catch (Exception malformed) {
            // Left out.
        }
        return found;
    }

    // ---------------------------------------------------------------- automatic reminders

    /** One trigger automatic reminders switch on for an app, with the settings it is given. */
    record DefaultTrigger(String slug, JSONObject config) {}

    /** One read tool polled for an app that has no trigger usable without the user choosing a target. */
    /**
     * An app read every {@link #POLL_MS}: its read tool and arguments, and an optional {@link Detail}
     * read for each item that changed, when the list alone does not say what happened.
     */
    record Poll(String tool, JSONObject arguments, Detail detail) {
        Poll(String tool, JSONObject arguments) {
            this(tool, arguments, null);
        }
    }

    /**
     * What a changed poll item holds: {@code tool} lists its newest entries (an Instagram
     * conversation's messages), called with the item's ID as the first of {@code idArguments} the
     * tool's schema names, plus {@code arguments}. Up to {@link #DETAIL_ENTRIES} entries, each cut to
     * a few short fields, are added to the item as {@code latestMessages}, before the privacy checks
     * the whole event goes through ({@link #deliver}). When the tool is missing, names none of the
     * arguments or fails, the item goes on as it is.
     */
    record Detail(String tool, List<String> idArguments, JSONObject arguments) {}

    static final int DETAIL_ENTRIES = 3, DETAIL_TEXT = 1000;
    private static final List<String> DETAIL_FIELDS = List.of("id", "created_time", "timestamp", "from", "to", "message", "text");

    /**
     * The triggers automatic reminders switch on per app (fifteen in all, inside the gateway's twenty).
     * Apps that need the user to choose a channel, a file or a list are not here.
     */
    static final Map<String, List<DefaultTrigger>> DEFAULT_TRIGGERS = new LinkedHashMap<>();
    /** Apps read every {@link #POLL_MS} instead: the newest of what the user was sent or shared. */
    static final Map<String, Poll> POLLS = new LinkedHashMap<>();
    static {
        try {
            defaults("gmail", "GMAIL_NEW_GMAIL_MESSAGE", new JSONObject().put("labelIds", "INBOX"));
            defaults("slack", "SLACK_DIRECT_MESSAGE_RECEIVED", null);
            defaults("notion", "NOTION_PAGE_CREATED", null);
            defaults("notion", "NOTION_COMMENT_CREATED", null);
            defaults("google-calendar", "GOOGLECALENDAR_EVENT_STARTING_SOON_TRIGGER", new JSONObject().put("minutesBeforeStart", 60).put("countdownWindowMinutes", 60));
            defaults("google-calendar", "GOOGLECALENDAR_EVENT_CANCELED_DELETED_TRIGGER", null);
            defaults("google-calendar", "GOOGLECALENDAR_GOOGLE_CALENDAR_EVENT_UPDATED_TRIGGER", null);
            defaults("google-calendar", "GOOGLECALENDAR_ATTENDEE_RESPONSE_CHANGED_TRIGGER", null);
            defaults("google-drive", "GOOGLEDRIVE_COMMENT_ADDED_TRIGGER", null);
            defaults("google-drive", "GOOGLEDRIVE_FILE_SHARED_PERMISSIONS_ADDED", null);
            defaults("google-tasks", "GOOGLETASKS_NEW_TASK_CREATED_TRIGGER", null);
            defaults("google-tasks", "GOOGLETASKS_TASK_UPDATED_TRIGGER", null);
            defaults("zoom", "ZOOM_NEW_CLOUD_RECORDING_TRIGGER", null);
            defaults("zoom", "ZOOM_NEW_MEETING_CREATED_TRIGGER", null);
            defaults("github", "GITHUB_ISSUE_ASSIGNED_TO_ME_TRIGGER", null);
            POLLS.put("google-sheets", new Poll("GOOGLESHEETS_SEARCH_SPREADSHEETS", new JSONObject().put("shared_with_me", true).put("max_results", 10)));
            POLLS.put("google-docs", new Poll("GOOGLEDOCS_SEARCH_DOCUMENTS", new JSONObject().put("shared_with_me", true).put("max_results", 10)));
            POLLS.put("google-meet", new Poll("GOOGLEMEET_LIST_CONFERENCE_RECORDS", new JSONObject().put("page_size", 10)));
            // A conversation in the list has only its ID and when it changed: its newest messages say what was sent (TAKU-583).
            POLLS.put("instagram", new Poll("INSTAGRAM_LIST_ALL_CONVERSATIONS", new JSONObject().put("limit", 10),
                    new Detail("INSTAGRAM_LIST_ALL_MESSAGES", List.of("conversation_id", "conversationId", "thread_id", "id"), new JSONObject().put("limit", DETAIL_ENTRIES))));
            POLLS.put("reddit", new Poll("REDDIT_LIST_INBOX_MESSAGES", new JSONObject().put("limit", 10)));
            // Google Photos is not polled: the gateway offers no GOOGLEPHOTOS_LIST_SHARED_ALBUMS (Google retired shared
            // album listing for other apps), so it has nothing to follow (remindersSource "none").
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void defaults(String app, String slug, JSONObject config) {
        DEFAULT_TRIGGERS.computeIfAbsent(app, key -> new ArrayList<>()).add(new DefaultTrigger(slug, config));
    }

    static final long POLL_MS = 10 * 60_000L, RETRY_TRIGGERS_MS = 60 * 60_000L;
    private static final int POLL_SEEN = 100;

    private static DefaultTrigger defaultTrigger(App app, String slug) {
        for (DefaultTrigger trigger : DEFAULT_TRIGGERS.getOrDefault(app.id, List.of())) if (trigger.slug().equalsIgnoreCase(slug)) return trigger;
        return null;
    }

    /** Whether automatic reminders should be brought in line now (an app was connected or disconnected); clears the flag. */
    boolean takeReconcileSoon() {
        boolean soon = reconcileSoon;
        reconcileSoon = false;
        return soon;
    }

    /** The signed-in account's key, or null when signed out or unknown right now. */
    String signedInAccount() {
        try {
            return account();
        } catch (Exception unknown) {
            return null;
        }
    }

    /**
     * As of the last {@link #reconcile}: each connected app whose reminders are on, with its
     * connection's {@link Target#pin}, which changes when the app is connected again; the automatic
     * reminders' sources ({@link FeedAgent#ensure}).
     */
    Map<String, String> reminderSources() {
        return reminderSources;
    }

    /** The Feed side of reminders; until then switching reminders off only changes triggers. */
    void attach(Reminders hooks) {
        reminders = hooks;
    }

    /** Whether {@code app}'s automatic reminders are on for {@code account}: on unless the user switched them off. */
    boolean remindersOn(String account, String app) {
        synchronized (stateLock) {
            try {
                return !contains(readReminders(account).getJSONArray("off"), app);
            } catch (Exception unreadable) {
                return true;
            }
        }
    }

    /**
     * Switches {@code app}'s automatic reminders on or off. On, its default triggers are switched on
     * now (as far as the gateway allows; the rest at the next {@link #reconcile}). Off, the triggers
     * automatic reminders switched on are switched off, polling stops and its cards are withdrawn.
     */
    private JSONObject setReminders(App app, boolean enabled) throws Exception {
        String account = requireAccount();
        synchronized (stateLock) {
            JSONObject state = readReminders(account);
            JSONArray off = state.getJSONArray("off"), kept = new JSONArray();
            for (int index = 0; index < off.length(); index++) if (!off.optString(index).equals(app.id)) kept.put(off.optString(index));
            if (!enabled) kept.put(app.id);
            state.put("off", kept);
            if (!enabled) state.getJSONObject("polls").remove(app.id);
            writeReminders(state);
        }
        // The reader's view of which apps are on (polling, the Feed subscriptions) follows at its next look, not in a quarter hour.
        reconcileSoon = true;
        // Off is complete on this phone at once: the cards go before anything remote is asked.
        if (!enabled) {
            Reminders hooks = reminders;
            if (hooks != null) hooks.forget(account, app.id);
        }
        JSONObject result = new JSONObject().put("id", app.id).put("reminders", followed(app) && enabled);
        JSONArray failed = new JSONArray();
        String connection;
        try {
            connection = connections().get(app.id);
        } catch (Failure unknown) {
            // The setting is saved; the gateway's triggers follow at the next reconcile (retried, further apart each time).
            connection = null;
            failed.put(unknown.code);
        }
        if (failed.length() == 0) result.put("connected", connection != null);
        if (connection != null) {
            try {
                reconcileApp(account, app, enabled, connection, activeTriggers(account), failed);
            } catch (Failure unavailable) {
                failed.put(unavailable.code);
            }
        }
        if (failed.length() > 0) result.put("pending", failed).put("status", "pending_reconciliation");
        else result.put("status", "applied");
        return result;
    }

    /**
     * Brings every app's default triggers in line with its reminders: on for connected apps whose
     * reminders are on, off (only those this device switched on) for the others. A trigger the
     * gateway does not offer is not asked for again; a limit (the account's twenty triggers, thirty
     * changes an hour) waits an hour.
     *
     * @return the connected apps whose reminders are on
     */
    java.util.Set<String> reconcile() throws Exception {
        String account = account();
        java.util.Set<String> on = new java.util.TreeSet<>();
        if (account == null) {
            reminderSources = Map.of();
            return on;
        }
        Map<String, String> connections = connections();
        Map<String, String> sources = new java.util.TreeMap<>();
        for (App app : CATALOG) {
            boolean want = connections.containsKey(app.id) && remindersOn(account, app.id);
            if (want && followed(app)) sources.put(app.id, pin(account, connections.get(app.id)));
        }
        reminderSources = java.util.Collections.unmodifiableMap(sources);
        JSONArray active = null;
        for (App app : CATALOG) {
            boolean want = connections.containsKey(app.id) && remindersOn(account, app.id);
            // An app with nothing to follow (no default trigger, no poll) is connected but not on: nothing to read for it.
            if (want && followed(app)) on.add(app.id);
            if (!DEFAULT_TRIGGERS.containsKey(app.id) || connections.get(app.id) == null) continue;
            if (active == null) active = activeTriggers(account);
            reconcileApp(account, app, want, connections.get(app.id), active, new JSONArray());
        }
        return on;
    }

    private void reconcileApp(String account, App app, boolean want, String connection, JSONArray active, JSONArray failed) throws Exception {
        long now = clock.now();
        for (DefaultTrigger trigger : DEFAULT_TRIGGERS.getOrDefault(app.id, List.of())) {
            boolean present = false;
            for (int index = 0; index < active.length(); index++) present |= matches(active.getJSONObject(index), connection, trigger.slug());
            JSONObject state;
            synchronized (stateLock) {
                state = readReminders(account);
            }
            JSONObject created = state.getJSONObject("created").optJSONObject(app.id);
            boolean ours = created != null && created.has(trigger.slug());
            if (want && !present) {
                if (contains(state.getJSONArray("unavailable"), trigger.slug()) || now < state.optLong("retryAt")) continue;
                try {
                    trigger(app, trigger.slug(), true, trigger.config());
                    remember(account, app.id, trigger.slug(), true);
                } catch (Failure refused) {
                    failed.put(trigger.slug());
                    synchronized (stateLock) {
                        JSONObject latest = readReminders(account);
                        if (java.util.Set.of("TRIGGER_NOT_FOUND", "UNKNOWN_CONNECTOR", "ACTION_BLOCKED", "INVALID_ARGUMENT", "UNSUPPORTED_PARAMETER").contains(refused.code))
                            latest.getJSONArray("unavailable").put(trigger.slug());
                        else if (java.util.Set.of("RATE_LIMITED", "TRIGGER_LIMIT").contains(refused.code)) latest.put("retryAt", now + RETRY_TRIGGERS_MS);
                        else if (refused.code.equals("NOT_CONNECTED") || refused.code.equals("OFFLINE")) { writeReminders(latest); return; }
                        writeReminders(latest);
                    }
                }
            } else if (!want && present && ours) {
                try {
                    trigger(app, trigger.slug(), false, null);
                    remember(account, app.id, trigger.slug(), false);
                } catch (Failure unavailable) {
                    failed.put(trigger.slug());
                }
            } else if (want && present && !ours) {
                // Switched on elsewhere (another device, the API): reminders now own it.
                remember(account, app.id, trigger.slug(), true);
            }
        }
    }

    private void remember(String account, String app, String slug, boolean on) throws Exception {
        synchronized (stateLock) {
            JSONObject state = readReminders(account);
            JSONObject created = state.getJSONObject("created");
            JSONObject mine = created.optJSONObject(app) == null ? new JSONObject() : created.getJSONObject(app);
            if (on) mine.put(slug, true);
            else mine.remove(slug);
            created.put(app, mine);
            writeReminders(state);
        }
    }

    /**
     * Reads, for each app in {@code apps} that is in {@link #POLLS} and whose last read is
     * {@link #POLL_MS} old, the newest of what the user was sent or shared, with the app's read tool.
     * The first read only notes what is there; later, each new item, or one whose time field
     * changed, goes to {@code sink} like a queued event, after the same checks. An app whose read
     * permission is not "allow" is not polled.
     *
     * @return how many items were handed on
     */
    int poll(java.util.Set<String> apps, EventSink sink) throws Exception {
        String account = account();
        if (account == null) return 0;
        int handed = 0;
        for (Map.Entry<String, Poll> entry : POLLS.entrySet()) {
            String id = entry.getKey();
            App app = find(id);
            // The set is the reader's last reconcile; the switch itself is what counts.
            if (app == null || !apps.contains(id) || !remindersOn(account, id)) continue;
            long now = clock.now();
            JSONObject seen;
            synchronized (stateLock) {
                JSONObject state = readReminders(account);
                JSONObject polls = state.getJSONObject("polls");
                seen = polls.optJSONObject(id) == null ? new JSONObject() : polls.getJSONObject(id);
            }
            long wait = POLL_MS * (1L << Math.min(seen.optInt("failures"), 3));
            if (seen.optLong("at") > 0 && now - seen.optLong("at") < wait && now >= seen.optLong("at")) continue;
            List<JSONObject> items;
            try {
                JSONObject result = execute(app, entry.getValue().tool(), new JSONObject(entry.getValue().arguments().toString()), false, "");
                if (!result.optBoolean("successful")) throw new Failure("GATEWAY_ERROR", "The read failed");
                items = pollItems(result.opt("data"));
                if (items == null) throw new Failure("GATEWAY_INVALID_RESPONSE", "No list in the answer");
            } catch (Failure failure) {
                seen.put("at", now).put("failures", seen.optInt("failures") + 1).put("error", failure.code);
                storePoll(account, id, seen);
                continue;
            }
            JSONObject known = seen.optJSONObject("seen") == null ? new JSONObject() : seen.getJSONObject("seen");
            boolean baseline = !seen.has("seen");
            JSONObject next = new JSONObject();
            for (JSONObject item : items) {
                String[] identity = pollIdentity(item);
                if (identity == null) continue;
                next.put(identity[0], identity[1]);
                if (baseline || known.has(identity[0]) && known.optString(identity[0]).equals(identity[1])) continue;
                JSONObject payload = entry.getValue().detail() == null ? item : detailed(app, entry.getValue().detail(), identity[0], item);
                JSONObject report = new JSONObject().put("app", app.id).put("appName", app.name).put("trigger", entry.getValue().tool())
                        .put("eventId", "poll:" + app.id + ":" + sha256(identity[0] + "\n" + identity[1]).substring(0, 32))
                        .put("eventType", "taku.poll").put("occurredAt", now).put("receivedAt", now).put("payload", payload);
                if (deliver(account, app, report, sink)) handed++;
            }
            // What was there before and is not in this page stays known, so it does not come back as new.
            for (java.util.Iterator<String> keys = known.keys(); keys.hasNext() && next.length() < POLL_SEEN; ) {
                String key = keys.next();
                if (!next.has(key)) next.put(key, known.get(key));
            }
            storePoll(account, id, new JSONObject().put("at", now).put("seen", next));
        }
        return handed;
    }

    /** {@code item} with its newest entries ({@link Detail}) as {@code latestMessages}, or {@code item} itself when they cannot be read. */
    private JSONObject detailed(App app, Detail detail, String id, JSONObject item) {
        try {
            JSONObject schema = tool(app, detail.tool()).optJSONObject("inputParameters");
            JSONObject properties = schema == null ? null : schema.optJSONObject("properties");
            String name = null;
            for (String candidate : detail.idArguments()) if (properties != null && properties.has(candidate)) { name = candidate; break; }
            if (name == null) return item;
            JSONObject arguments = new JSONObject();
            for (java.util.Iterator<String> keys = detail.arguments().keys(); keys.hasNext(); ) {
                String key = keys.next();
                if (properties.has(key)) arguments.put(key, detail.arguments().get(key));
            }
            JSONObject result = execute(app, detail.tool(), arguments.put(name, id), false, "");
            List<JSONObject> entries = result.optBoolean("successful") ? pollItems(result.opt("data")) : null;
            if (entries == null || entries.isEmpty()) return item;
            JSONArray latest = new JSONArray();
            for (JSONObject entry : entries.subList(0, Math.min(DETAIL_ENTRIES, entries.size()))) latest.put(brief(entry));
            return new JSONObject(item.toString()).put("latestMessages", latest);
        } catch (Exception unavailable) {
            return item;
        }
    }

    /**
     * How an app is asked whether one item of it still stands: {@code tool} reads the item by its ID, given as the
     * first of {@code idArguments} the tool's schema names, plus those of {@code arguments} it names. The item is gone
     * when the answer holds it with {@code goneField} equal to {@code goneValue}.
     */
    record SourceCheck(String tool, List<String> idArguments, JSONObject arguments, String goneField, String goneValue) {}

    /**
     * Apps whose items automatic reminders look up again while a card shows them ({@link FeedAgent#recheck}): a
     * cancellation reaches the phone as one event per item, and when several are cancelled together not every one
     * arrives. Google Calendar answers a cancelled or deleted event with {@code status: "cancelled"}.
     */
    static final Map<String, SourceCheck> SOURCE_CHECKS = new LinkedHashMap<>();
    static {
        try {
            SOURCE_CHECKS.put("google-calendar", new SourceCheck("GOOGLECALENDAR_EVENTS_GET", List.of("event_id", "eventId"),
                    new JSONObject().put("calendar_id", "primary"), "status", "cancelled"));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** What an item's own app says of it now ({@link #presence}). */
    enum Presence { THERE, GONE, UNKNOWN }

    /**
     * Whether {@code app}'s item {@code id} still stands there, read with the app's own read tool under the
     * permission the user gave reads: an app whose read permission is not "allow" is not asked. Only the app's plain
     * word that the item is cancelled counts as {@link Presence#GONE}. A read that fails, also with "not found" (the
     * item may be in another calendar than the one asked), an answer without the item, and an app with no
     * {@link #SOURCE_CHECKS} entry are {@link Presence#UNKNOWN}, and nothing is done about them.
     */
    Presence presence(String appId, String id) {
        SourceCheck check = SOURCE_CHECKS.get(appId);
        App app = find(appId);
        if (check == null || app == null || id.isEmpty()) return Presence.UNKNOWN;
        try {
            JSONObject schema = tool(app, check.tool()).optJSONObject("inputParameters");
            JSONObject properties = schema == null ? null : schema.optJSONObject("properties");
            String name = null;
            for (String candidate : check.idArguments()) if (properties != null && properties.has(candidate)) { name = candidate; break; }
            if (name == null) return Presence.UNKNOWN;
            JSONObject arguments = new JSONObject();
            for (java.util.Iterator<String> keys = check.arguments().keys(); keys.hasNext(); ) {
                String key = keys.next();
                if (properties.has(key)) arguments.put(key, check.arguments().get(key));
            }
            JSONObject result = execute(app, check.tool(), arguments.put(name, id), false, "");
            if (!result.optBoolean("successful")) return Presence.UNKNOWN;
            JSONObject found = named(result.opt("data"), id);
            if (found == null) return Presence.UNKNOWN;
            return check.goneValue().equals(found.optString(check.goneField())) ? Presence.GONE : Presence.THERE;
        } catch (Exception unavailable) {
            return Presence.UNKNOWN;
        }
    }

    /** The object in a read tool's answer (which may be JSON text) whose {@code id} is {@code id}, breadth first; null when none is. */
    static JSONObject named(Object data, String id) {
        Object root = data;
        if (data instanceof String text) {
            try {
                root = new org.json.JSONTokener(text).nextValue();
            } catch (Exception notJson) {
                return null;
            }
        }
        java.util.ArrayDeque<Object> queue = new java.util.ArrayDeque<>();
        queue.add(root);
        for (int visited = 0; !queue.isEmpty() && visited < 400; visited++) {
            Object value = queue.poll();
            if (value instanceof JSONObject object) {
                if (id.equals(object.optString("id"))) return object;
                for (java.util.Iterator<String> keys = object.keys(); keys.hasNext(); ) queue.add(object.opt(keys.next()));
            } else if (value instanceof JSONArray array) {
                for (int index = 0; index < array.length() && index < 50; index++) queue.add(array.opt(index));
            }
        }
        return null;
    }

    /** An entry's few fields worth judging it by (who, when, what), each text cut to {@link #DETAIL_TEXT}. */
    private static JSONObject brief(JSONObject entry) throws Exception {
        JSONObject out = new JSONObject();
        for (String field : DETAIL_FIELDS) {
            Object value = entry.opt(field);
            if (value == null || JSONObject.NULL.equals(value)) continue;
            if (value instanceof JSONObject person) {
                JSONObject kept = new JSONObject();
                for (String key : new String[] {"id", "username", "name"}) if (person.opt(key) instanceof String text) kept.put(key, clipped(text, 120));
                if (kept.length() > 0) out.put(field, kept);
            } else if (value instanceof String text) {
                out.put(field, clipped(text, DETAIL_TEXT));
            } else if (value instanceof Number) {
                out.put(field, value);
            }
        }
        return out;
    }

    /** Keeps {@code app}'s last read, unless its reminders were switched off while it was read. */
    private void storePoll(String account, String app, JSONObject seen) throws Exception {
        synchronized (stateLock) {
            JSONObject state = readReminders(account);
            if (contains(state.getJSONArray("off"), app)) return;
            state.getJSONObject("polls").put(app, seen);
            writeReminders(state);
        }
    }

    /**
     * The items of a read tool's answer: the first array of objects in it (the answer may be JSON
     * text), breadth first; an empty list when its only arrays are empty, or when it has no array and
     * nothing else but paging fields (Google Meet answers {@code {}} when there are no records); null
     * when it has none but other content.
     */
    static List<JSONObject> pollItems(Object data) {
        Object root = data;
        if (data instanceof String text) {
            try {
                root = new org.json.JSONTokener(text).nextValue();
            } catch (Exception notJson) {
                return null;
            }
        }
        java.util.ArrayDeque<Object> queue = new java.util.ArrayDeque<>();
        queue.add(root);
        boolean empty = false;
        for (int visited = 0; !queue.isEmpty() && visited < 400; visited++) {
            Object value = queue.poll();
            if (value instanceof JSONArray array) {
                if (array.length() == 0) { empty = true; continue; }
                if (array.opt(0) instanceof JSONObject) {
                    List<JSONObject> items = new ArrayList<>();
                    for (int index = 0; index < array.length() && items.size() < 50; index++) if (array.opt(index) instanceof JSONObject item) items.add(item);
                    return items;
                }
            } else if (value instanceof JSONObject object) {
                for (java.util.Iterator<String> keys = object.keys(); keys.hasNext(); ) queue.add(object.opt(keys.next()));
            }
        }
        return empty || blank(root) ? new ArrayList<>() : null;
    }

    /** Nothing but empty objects, nulls, empty text and paging fields ({@code nextPageToken}, {@code cursor}). */
    private static boolean blank(Object value) {
        if (value == null || JSONObject.NULL.equals(value)) return true;
        if (value instanceof String text) return text.isBlank();
        if (!(value instanceof JSONObject object)) return false;
        for (java.util.Iterator<String> keys = object.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!key.toLowerCase(Locale.ROOT).matches(".*(page_?token|cursor|next_?page).*") && !blank(object.opt(key))) return false;
        }
        return true;
    }

    /** An item's ID and the time it last changed (or an empty state), or null without an ID. */
    static String[] pollIdentity(JSONObject item) {
        JSONObject nested = item.optJSONObject("data"), body = nested != null && item.has("kind") ? nested : item;
        String id = "";
        for (String field : new String[] {"id", "name", "message_id", "conversation_id", "spreadsheetId", "documentId", "resourceName"}) {
            Object value = body.opt(field);
            if (value instanceof String text && !text.isBlank() || value instanceof Number) { id = value.toString(); break; }
        }
        if (id.isEmpty() || id.length() > 300) return null;
        String state = "";
        for (String field : new String[] {"modifiedTime", "modified_time", "updatedTime", "updated_time", "updated", "endTime", "end_time", "mediaItemsCount", "created_utc", "createdTime", "created_time"}) {
            Object value = body.opt(field);
            if (value != null && !JSONObject.NULL.equals(value) && !value.toString().isBlank()) { state = value.toString(); break; }
        }
        return new String[] {id, state};
    }

    /**
     * Hands one event to {@code sink} unless its app's reminders are off or it is sensitive
     * ({@link ConnectorSafety}), which is counted under its category and nothing else is kept.
     *
     * @return whether it was handed on
     */
    private boolean deliver(String account, App app, JSONObject report, EventSink sink) throws Exception {
        if (!remindersOn(account, app.id)) return false;
        String category = ConnectorSafety.category(report.opt("payload"));
        if (category != null) {
            synchronized (stateLock) {
                JSONObject state = readReminders(account);
                String today = java.time.LocalDate.now(DeviceZone.current()).toString();
                JSONObject filtered = state.optJSONObject("filtered");
                if (filtered == null || !today.equals(filtered.optString("day"))) filtered = new JSONObject().put("day", today).put("counts", new JSONObject());
                JSONObject counts = filtered.getJSONObject("counts");
                counts.put(category, counts.optInt(category) + 1);
                state.put("filtered", filtered);
                writeReminders(state);
            }
            return false;
        }
        sink.accept(report);
        return true;
    }

    /**
     * {@code connectors/feed}: each catalog app's automatic reminders (on or off, connected, its
     * default triggers and whether it is polled), today's filtered event counts by category, and the
     * Feed side (budget, tracked items, cards, what the user did with them).
     */
    private JSONObject feedStatus() throws Exception {
        String account = requireAccount();
        JSONObject state;
        synchronized (stateLock) {
            state = readReminders(account);
        }
        Map<String, String> connections;
        try {
            connections = connections();
        } catch (Failure unknown) {
            connections = Map.of();
        }
        JSONArray apps = new JSONArray();
        for (App app : CATALOG) {
            JSONArray triggers = new JSONArray();
            for (DefaultTrigger trigger : DEFAULT_TRIGGERS.getOrDefault(app.id, List.of())) triggers.put(trigger.slug());
            JSONObject row = new JSONObject().put("id", app.id).put("reminders", followed(app) && !contains(state.getJSONArray("off"), app.id))
                    .put("connected", connections.containsKey(app.id)).put("defaultTriggers", triggers)
                    .put("source", triggers.length() > 0 ? "triggers" : POLLS.containsKey(app.id) ? "polling" : "none");
            JSONObject poll = state.getJSONObject("polls").optJSONObject(app.id);
            if (poll != null && POLLS.containsKey(app.id)) row.put("polledAt", poll.optLong("at")).put("pollError", poll.optString("error"));
            apps.put(row);
        }
        JSONObject filtered = state.optJSONObject("filtered");
        String today = java.time.LocalDate.now(DeviceZone.current()).toString();
        JSONObject result = new JSONObject().put("apps", apps)
                .put("filteredToday", filtered != null && today.equals(filtered.optString("day")) ? filtered.getJSONObject("counts") : new JSONObject());
        Reminders hooks = reminders;
        if (hooks != null) {
            JSONObject feed = hooks.status(account);
            for (java.util.Iterator<String> keys = feed.keys(); keys.hasNext(); ) {
                String key = keys.next();
                result.put(key, feed.get(key));
            }
        }
        return result;
    }

    private static boolean contains(JSONArray values, String value) {
        for (int index = 0; values != null && index < values.length(); index++) if (values.optString(index).equals(value)) return true;
        return false;
    }

    /** The account's reminder state; a fresh one (everything on) for another account's file or a damaged one. */
    private JSONObject readReminders(String account) throws org.json.JSONException {
        JSONObject state = null;
        try {
            File file = new File(directory, "reminders.json");
            if (file.isFile()) state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            // Starts over: everything on, nothing switched on yet.
        }
        if (state == null || !state.optString("account").equals(account)) state = new JSONObject().put("account", account);
        for (String field : new String[] {"off", "unavailable"}) if (state.optJSONArray(field) == null) state.put(field, new JSONArray());
        for (String field : new String[] {"created", "polls"}) if (state.optJSONObject(field) == null) state.put(field, new JSONObject());
        return state;
    }

    private void writeReminders(JSONObject state) throws IOException {
        write("reminders.json", state.toString());
    }

    /**
     * Whether the account has a trigger switched on, as far as this device has seen: the last time
     * it listed or changed them, or received an event. One switched on from another device shows
     * here only then, so a reader should still look now and again when this says no.
     */
    boolean expectsEvents() {
        try {
            String account = account();
            if (account == null) return false;
            synchronized (stateLock) {
                return readEvents(account).optInt("triggers") > 0;
            }
        } catch (Exception unknown) {
            return false;
        }
    }

    private void expect(String account, int triggers) {
        synchronized (stateLock) {
            try {
                JSONObject state = readEvents(account);
                if (state.optInt("triggers", -1) == triggers) return;
                write("events.json", state.put("triggers", Math.max(0, triggers)).toString());
            } catch (Exception unwritable) {
                // Only how often the queue is read depends on it.
            }
        }
    }

    private void storeEvents(String account, long cursor, long acked) throws Exception {
        synchronized (stateLock) {
            write("events.json", readEvents(account).put("cursor", cursor).put("acked", acked).toString());
        }
    }

    /** How far {@code account} has read its event queue; from the start for another account's file or a damaged one. */
    private JSONObject readEvents(String account) throws org.json.JSONException {
        JSONObject state = null;
        try {
            File file = new File(directory, "events.json");
            if (file.isFile()) state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            // Read from the start again: the sink tells repeats apart.
        }
        if (state == null || !state.optString("account").equals(account)) state = new JSONObject().put("account", account);
        return state;
    }

    /** Each connected app's present connection. */
    private Map<String, String> connections() throws Exception {
        Checked recent = checked;
        if (recent != null && clock.now() - recent.at < CONNECTED_CHECK_MS && recent.account.equals(account())) return recent.connections;
        Listing listing = list();
        if (!listing.known) throw listing.failure;
        return listing.connections;
    }

    private static App byToolkit(String toolkit) {
        for (App app : CATALOG) if (app.toolkit.equals(toolkit.toLowerCase(Locale.ROOT))) return app;
        return null;
    }

    /**
     * A gateway time in milliseconds, or 0. The queue gives Postgres's text form
     * ({@code 2026-12-17 12:20:00.123+00}); ISO-8601 and epoch milliseconds are read too.
     */
    static long millis(String instant) {
        if (instant == null || instant.isBlank()) return 0;
        String text = instant.trim();
        if (text.matches("\\d{12,14}")) return Long.parseLong(text);
        text = text.replaceFirst("^(\\d{4}-\\d{2}-\\d{2}) ", "$1T").replaceFirst("([+-]\\d{2})$", "$1:00").replaceFirst("([+-]\\d{2})(\\d{2})$", "$1:$2");
        try {
            return java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (Exception notOffset) {
            try {
                return java.time.Instant.parse(text).toEpochMilli();
            } catch (Exception unreadable) {
                return 0;
            }
        }
    }

    /**
     * {@code read}, {@code write} or {@code high_risk} for a tool about to run, without running it.
     * Fails as {@link #execute} would for an app that is not connected, a foreign tool, or a change
     * to a read-only app, so no confirmation card is shown for something that cannot run.
     */
    String riskOf(String appId, String slug) throws Exception {
        App app = find(appId);
        if (app == null) throw new Failure("UNKNOWN_CONNECTOR", "This app is not in the connector list");
        if (!slug.matches("[A-Za-z0-9_]{2,160}")) throw new Failure("INVALID_ARGUMENT", "Invalid tool");
        requireConnected(app);
        String risk = risk(tool(app, slug));
        if (policy(app, risk, requireAccount()).equals("block")) throw blocked(app, risk);
        return risk;
    }

    /** What a confirmation card is shown for. */
    static final class Target {
        /** The outside account the app is signed in to, as the gateway names it; empty when it gave none. */
        final String label;
        /** Stands for the Taku account and the app's connection, without naming either. */
        final String pin;

        Target(String label, String pin) {
            this.label = label; this.pin = pin;
        }
    }

    /** The account and connection a tool of this app would run with now. */
    Target target(String appId) throws Exception {
        App app = find(appId);
        if (app == null) throw new Failure("UNKNOWN_CONNECTOR", "This app is not in the connector list");
        String account = requireAccount(), connection = requireConnected(app);
        Checked recent = checked;
        String label = recent == null || !recent.account.equals(account) ? "" : recent.labels.getOrDefault(app.id, "");
        return new Target(label, pin(account, connection));
    }

    private static String pin(String account, String connection) {
        return sha256(account + "\n" + connection);
    }

    // Reddit search must stay blocked for every conversation that used a connector.
    // Archive keeps the history resumable, so only a confirmed deletion retires the marker.
    /** Guarded by {@code stateLock}; null until first read from {@code threads.json}. */
    private java.util.LinkedHashSet<String> used;

    /**
     * Remembers that this conversation ran a connected app's tool, so it may hold the user's mail,
     * files or calendar from then on. Kept across restarts, as the conversation is.
     */
    void recordUse(String thread) {
        if (thread.isEmpty()) return;
        synchronized (stateLock) {
            java.util.LinkedHashSet<String> threads = usedLocked();
            if (!threads.add(thread)) return;
            try {
                write("threads.json", new JSONArray(threads).toString());
            } catch (IOException unwritable) {
                // Still remembered until the broker restarts.
            }
        }
    }

    void forgetDeletedThread(String thread) {
        synchronized (stateLock) {
            java.util.LinkedHashSet<String> threads = usedLocked();
            if (!threads.remove(thread)) return;
            try {
                write("threads.json", new JSONArray(threads).toString());
            } catch (IOException unwritable) {
                // Keep the restriction if the updated record could not be committed.
                threads.add(thread);
            }
        }
    }

    /** Whether {@link #recordUse} was called for this conversation. */
    boolean usedIn(String thread) {
        synchronized (stateLock) {
            return usedLocked().contains(thread);
        }
    }

    private java.util.LinkedHashSet<String> usedLocked() {
        if (used == null) {
            used = new java.util.LinkedHashSet<>();
            try {
                File file = new File(directory, "threads.json");
                if (file.isFile()) {
                    JSONArray saved = new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                    for (int index = 0; index < saved.length(); index++) if (!saved.optString(index).isEmpty()) used.add(saved.optString(index));
                }
            } catch (Exception unreadable) {
                // A damaged file starts the record again.
            }
        }
        return used;
    }

    /** Whether the user is asked before the app's tools of this kind run. */
    boolean asks(String appId, String risk) throws Exception {
        App app = find(appId);
        return app == null || !policy(app, risk, requireAccount()).equals("allow");
    }

    private static Failure blocked(App app, String risk) {
        return new Failure("ACTION_BLOCKED", app.readOnly && !risk.equals("read") ? app.name + " is read-only in Taku"
                : "The user has blocked this kind of " + app.name + " tool in its Connector permissions");
    }

    /** The app's tools as the gateway lists them for its toolkit; kept for ten minutes, as the gateway keeps them. */
    private JSONArray catalog(App app) throws Exception {
        Cached cached = toolCache.get(app.toolkit);
        if (cached != null && clock.now() - cached.at < TOOL_CACHE_MS) return cached.tools;
        JSONArray listed = data(request("GET", "/v1/tools?toolkit=" + encode(app.toolkit), null, READ_TIMEOUT_MS)).optJSONArray("tools");
        JSONArray tools = new JSONArray();
        for (int index = 0; listed != null && index < listed.length(); index++) {
            JSONObject tool = listed.optJSONObject(index);
            // The list is the toolkit's own; an entry that names another toolkit is dropped.
            if (tool == null || tool.optString("slug").isEmpty() || !app.toolkit.equals(tool.optString("toolkit", app.toolkit).toLowerCase(Locale.ROOT))) continue;
            tools.put(tool);
        }
        toolCache.put(app.toolkit, new Cached(tools, clock.now()));
        return tools;
    }

    /** A tool belongs to an app when the gateway lists it for the app's toolkit; nothing else can be run as that app's. */
    private JSONObject tool(App app, String slug) throws Exception {
        JSONArray tools = catalog(app);
        for (int index = 0; index < tools.length(); index++)
            if (tools.getJSONObject(index).optString("slug").equalsIgnoreCase(slug)) return tools.getJSONObject(index);
        throw new Failure("TOOL_NOT_FOUND", app.name + " has no tool named " + slug.toUpperCase(Locale.ROOT) + ". Find its tools with a search first");
    }

    /**
     * A tool call needs its app connected, and the gateway needs to be told which connection. The
     * last list answers for a minute, so a turn of several calls reads the gateway's connections
     * once rather than before every call; the gateway still refuses a call on a connection that
     * went away in between.
     */
    private String requireConnected(App app) throws Exception {
        Checked recent = checked;
        if (recent != null && clock.now() - recent.at < CONNECTED_CHECK_MS && recent.connections.containsKey(app.id)
                && recent.account.equals(account())) return recent.connections.get(app.id);
        Listing listing = list();
        // Not knowing is not the same as not connected.
        if (!listing.known) throw listing.failure;
        String connection = listing.connections.get(app.id);
        if (connection == null || connection.isEmpty())
            throw new Failure("NOT_CONNECTED", app.name + " is not connected. The user connects it on the Connector page");
        return connection;
    }

    /**
     * The gateway's own classification: {@code read}, {@code write} or {@code high_risk} (sends,
     * publishes or deletes). Anything else counts as a write, so it is confirmed rather than run silently.
     */
    static String risk(JSONObject tool) {
        String risk = tool.optString("risk");
        return risk.equals("read") || risk.equals("high_risk") ? risk : "write";
    }

    /** The {@code data} of an enveloped answer. */
    private static JSONObject data(JSONObject envelope) throws Failure {
        JSONObject data = envelope.optJSONObject("data");
        if (data == null) throw new Failure("GATEWAY_INVALID_RESPONSE", "The connector service answered in a form this device does not understand");
        return data;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The signed-in account that {@code state.json} is kept for, or null when signed out. */
    private String account() throws IOException {
        TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
        return token.accessToken == null ? null : subject(token.accessToken);
    }

    private String requireAccount() throws IOException {
        TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
        if (token.accessToken == null) throw signedOut(token);
        return subject(token.accessToken);
    }

    private static Failure signedOut(TakuProxyRelay.TokenResult token) {
        if (String.valueOf(token.errorCode).equals("ERR_TRANSIENT_OFFLINE")) return new Failure("OFFLINE", "Taku account is unreachable");
        return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account to use connectors");
    }

    /**
     * The account an access token belongs to: the {@code sub} of the JWT. A token that is not a
     * readable JWT stands only for itself, so stored state is never carried to an unknown account.
     */
    static String subject(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length == 3) {
                String subject = new JSONObject(new String(java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)).optString("sub");
                if (!subject.isEmpty()) return "sub:" + subject;
            }
        } catch (Exception notJwt) {
            // Falls through to the token itself.
        }
        return "token:" + sha256(token);
    }

    private static String sha256(String text) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte value : java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))
                hex.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record GatewayResponse(JSONObject body, int status, String ray) {}

    private JSONObject request(String method, String path, JSONObject body, int readTimeout) throws IOException {
        return request(method, path, body, readTimeout, false);
    }

    /**
     * {@code changes}: the request runs a tool that changes something. Once such a request has been
     * sent, a missing or failed answer does not mean nothing happened, and the failure says so
     * ({@code OUTCOME_UNKNOWN}) instead of inviting a second run.
     */
    private JSONObject request(String method, String path, JSONObject body, int readTimeout, boolean changes) throws IOException {
        return requestWithMetadata(method, path, body, readTimeout, changes).body();
    }

    private GatewayResponse requestWithMetadata(String method, String path, JSONObject body, int readTimeout, boolean changes) throws IOException {
        TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
        for (int attempt = 0; ; attempt++) {
            if (token.accessToken == null) throw signedOut(token);
            HttpURLConnection connection;
            int status = 0;
            boolean sent = false;
            String text, ray;
            try {
                connection = PhoneNetwork.openConnection(URI.create(base + path).toURL());
                connection.setRequestMethod(method);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(readTimeout);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("Authorization", "Bearer " + token.accessToken);
                connection.setRequestProperty("Accept", "application/json");
                if (body != null) {
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setFixedLengthStreamingMode(bytes.length);
                    connection.getOutputStream().write(bytes);
                    connection.getOutputStream().flush();
                    sent = true;
                }
                status = connection.getResponseCode();
                ray = connection.getHeaderField("cf-ray");
                text = read(status >= 400 ? connection.getErrorStream() : connection.getInputStream());
            } catch (Failure failure) {
                // Too much data came back. For a change that the gateway accepted, the change is done.
                if (changes && status >= 200 && status < 300)
                    throw new Failure("RESULT_TOO_LARGE", "The action was carried out, but its result was too large to read. Do not run it again");
                throw failure;
            } catch (IOException offline) {
                if (changes && sent) throw unknownOutcome();
                throw new Failure("OFFLINE", "The connector service is unreachable");
            }
            connection.disconnect();
            JSONObject json;
            try {
                json = text.isBlank() ? new JSONObject() : new JSONObject(text);
            } catch (Exception invalid) {
                json = new JSONObject();
            }
            if (status >= 200 && status < 300) return new GatewayResponse(json, status, bounded(ray == null ? "" : ray));
            // A 401 of the gateway's own is the account's token; one with a kind is the outside app's sign-in.
            if (status == 401 && json.optString("kind").isEmpty() && attempt == 0) {
                token = tokens.getAccessToken(true);
                continue;
            }
            // The gateway's own failures (internal_error) happen before the tool is run; anything else may have run it.
            if (changes && status >= 500 && status != 501 && !json.optString("kind").equals("internal_error")) throw unknownOutcome();
            Failure failure = failure(status, json);
            failure.status = status;
            JSONObject detail = json.optJSONObject("error");
            String named = json.optString("code", json.opt("error") instanceof String ? json.optString("error") : "");
            if (named.isEmpty() && detail != null) named = detail.optString("hint").matches("[a-z0-9_]{1,80}") ? detail.optString("hint") : "";
            failure.gatewayCode = bounded(named.isEmpty() ? json.optString("kind") : named);
            failure.ray = bounded(ray == null ? "" : ray);
            throw failure;
        }
    }

    private static Failure unknownOutcome() {
        return new Failure("OUTCOME_UNKNOWN", "The action was sent but no clear answer came back, so it may or may not have happened."
                + " Do not run it again; check in the app first, for example with a read tool");
    }

    private static Failure failure(int status, JSONObject json) {
        JSONObject error = json.optJSONObject("error");
        String message = error != null ? error.optString("message") : json.optString("message");
        String hint = error != null ? error.optString("hint") : "";
        String kind = json.optString("kind"), code = json.optString("code", json.opt("error") instanceof String ? json.optString("error") : "");
        // The outside app refused its own credentials: the connection has to be made again.
        if (kind.equals("auth_expired")) return new Failure("NOT_CONNECTED", "The app's sign-in has expired or was withdrawn. The user reconnects it on the Connector page");
        if (kind.equals("confirmation_required")) return new Failure("CONFIRMATION_REQUIRED", "This action needs the user's confirmation first");
        if (status == 401) return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account to use connectors");
        if (status == 428) return new Failure("ACCOUNT_SETUP_REQUIRED", "Finish setting up your Taku account in the browser first");
        if (hint.equals("trigger_quota_exceeded")) return new Failure("TRIGGER_LIMIT", "At most " + MAX_TRIGGERS + " triggers can be switched on for one account. Switch one off first");
        if (hint.equals("trigger_not_found")) return new Failure("TRIGGER_NOT_FOUND", "This trigger is not switched on");
        if (status == 429 || kind.equals("rate_limited")) return new Failure("RATE_LIMITED", "Too many connector requests. Try again later");
        if (status == 409 && code.equals("stale_revision")) return new Failure("STALE", "The connection list changed");
        if (hint.equals("unsupported_toolkit")) return new Failure("UNKNOWN_CONNECTOR", "The connector service does not offer this app");
        if (status == 404 || kind.equals("not_found")) return new Failure(code.equals("connection_not_found") || hint.startsWith("connected_account_not_found") ? "NOT_CONNECTED" : "TOOL_NOT_FOUND",
                message.isEmpty() ? "Not found" : message);
        if (status == 403 || kind.equals("blocked_action") && status != 410) return new Failure("ACTION_BLOCKED", message.isEmpty() ? "This action is not allowed" : message);
        if (status == 402) return new Failure("CREDITS_EXHAUSTED", "This app is unavailable right now");
        if (status == 501 || status == 410) return new Failure("GATEWAY_UNAVAILABLE", "Connectors are not available on this service");
        if (status >= 400 && status < 500) return new Failure("INVALID_ARGUMENT", message.isEmpty() ? "The request was rejected" : message);
        return new Failure("GATEWAY_ERROR", "The connector service failed (HTTP " + status + "). Try again later");
    }

    /** A gateway-supplied identifier, kept short and plain before it is passed on. */
    private static String bounded(String value) {
        String plain = value.replaceAll("[^A-Za-z0-9_.:-]", "");
        return plain.substring(0, Math.min(plain.length(), 80));
    }

    private static String read(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > MAX_RESPONSE_BYTES) throw new Failure("RESULT_TOO_LARGE", "The app returned too much data. Ask for less");
                out.write(buffer, 0, count);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    /** The stored state of {@code account}; empty for no account or when the file is another account's. */
    private JSONObject readState(String account) throws org.json.JSONException {
        JSONObject state = null;
        if (account != null) try {
            File file = new File(directory, "state.json");
            if (file.isFile()) state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            // A damaged file is the same as no started sign-ins: the gateway still knows what is connected.
        }
        if (state == null || !state.optString("account").equals(account)) state = new JSONObject();
        if (account != null) state.put("account", account);
        if (state.optJSONObject("pending") == null) state.put("pending", new JSONObject());
        if (state.optJSONObject("permissions") == null) state.put("permissions", new JSONObject());
        return state;
    }

    private void writeState(JSONObject state) throws IOException {
        write("state.json", state.toString());
    }

    /** Replaces an owner-only file of the connectors directory in one step. */
    private void write(String name, String text) throws IOException {
        Path root = directory.toPath();
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX test file systems.
        }
        Path temp = Files.createTempFile(root, ".write-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX test file systems.
            }
            Files.write(temp, text.getBytes(StandardCharsets.UTF_8));
            Files.move(temp, root.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
