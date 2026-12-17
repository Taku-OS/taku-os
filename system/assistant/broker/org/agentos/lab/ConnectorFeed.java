package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Home Feed cards for what the user's connected apps report: an email thread, a direct message, an
 * event about to start, a new page. Each is one tracked item with one card. A later event about
 * the same thread, conversation, event or page replaces that card instead of adding another, and
 * the card is withdrawn when it expires, when its trigger is switched off, when its app is
 * disconnected and when another Taku account signs in.
 *
 * Which events become a card is decided by fixed rules, with no model: only the four triggers the
 * gateway recommends for the Feed ({@link #TRIGGERS}), never mail Gmail filed as promotions,
 * social or forums or outside the inbox, never an event carrying a one-time code, and at most
 * {@link #PER_APP} cards an app (the oldest gives way). Every other event still reaches the event
 * bus as source {@code connector}.
 *
 * The app's data has no schema Taku controls, so each field is looked up under the names the
 * service documents for the trigger and the card is built from whatever was found; an event
 * without the ID that names its thread, conversation, event or page makes no card. Two triggers
 * say little: a Slack direct message names its sender only by user ID, and a new Notion page comes
 * with its ID and workspace but neither title nor link. Their cards say so plainly (the link is
 * made from the ID) and leave the rest to the hand-off to Taku, which reads the item itself. What is kept
 * ({@code feed.json}, owner-only, one account's) is what a card shows, so that it can be published
 * again after a failed attempt.
 */
final class ConnectorFeed {
    /** The Home Feed's {@code feed/publish {card}} and {@code feed/retract {id}}. */
    interface Feed {
        void call(String method, JSONObject argument) throws Exception;
    }

    /** The Home Feed answered and refused, with its code ({@code INVALID_CARD}, {@code NOT_FOUND}, ...). */
    static final class Refused extends IOException {
        final String code;

        Refused(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    static final String GMAIL_MESSAGE = "GMAIL_NEW_GMAIL_MESSAGE", CALENDAR_SOON = "GOOGLECALENDAR_EVENT_STARTING_SOON_TRIGGER",
            SLACK_DM = "SLACK_DIRECT_MESSAGE_RECEIVED", NOTION_PAGE = "NOTION_PAGE_CREATED";
    /** The triggers that make a card: the ones the gateway marks {@code recommended} for the Feed. */
    static final Set<String> TRIGGERS = Set.of(GMAIL_MESSAGE, CALENDAR_SOON, SLACK_DM, NOTION_PAGE);
    static final String EMAIL = "email", MESSAGE = "message", MEETING = "meeting", PAGE = "page";
    /** How long a message or page card stays; an event's card stays until the event ends, or this long after it starts. */
    static final long MESSAGE_MS = 24 * 3_600_000L, MEETING_AFTER_START_MS = 30 * 60_000L, MEETING_UNKNOWN_MS = 2 * 3_600_000L;
    static final int PER_APP = 3;
    /** Above the Feed's design samples and beside Taku Memory's reminders (1.1 to 1.3); an event about to start comes first. */
    static final double RANK_PAGE = 1.12, RANK_MESSAGE = 1.15, RANK_MEETING = 1.25;
    private static final String SCHEMA = "taku.feed-card/1", CATALOG = "taku-feed-1", ICON = "asset:feed/icons/sparkle-8.svg", PREFIX = "rec.connector.";
    private static final Set<String> GMAIL_UNWANTED = Set.of("SPAM", "TRASH", "DRAFT", "SENT", "CATEGORY_PROMOTIONS", "CATEGORY_SOCIAL", "CATEGORY_FORUMS");
    private static final Set<String> SLACK_NOT_A_MESSAGE = Set.of("message_changed", "message_deleted", "channel_join", "channel_leave");
    /** Home Feed codes that will not change on another attempt. */
    private static final Set<String> FINAL_CODES = Set.of("INVALID_CARD", "INVALID_ARGUMENT", "CARD_TOO_LARGE", "ID_CONFLICT", "NOT_AGENT_CARD");

    private final File directory;
    private final Feed feed;
    private final Connectors.Clock clock;
    private final Supplier<String> language;
    private final ZoneId zone;
    private JSONObject state;

    ConnectorFeed(File directory, Feed feed, Connectors.Clock clock, Supplier<String> language, ZoneId zone) {
        this.directory = directory;
        this.feed = feed;
        this.clock = clock;
        this.language = language;
        this.zone = zone;
    }

    // ---------------------------------------------------------------- events in

    /**
     * Takes one event as {@link Connectors#pull} hands it on. Never throws: a card that cannot be
     * published now is kept and tried again by {@link #tend}.
     *
     * @return {@code published}, {@code updated}, {@code duplicate} (this event already made the card),
     *     {@code failed}, or why the event makes no card
     */
    synchronized String accept(String account, JSONObject event) {
        try {
            JSONObject items = load(account).getJSONObject("items");
            JSONObject item = item(event, clock.now());
            if (item.has("skip")) return item.getString("skip");
            String id = item.getString("cardId");
            JSONObject before = items.optJSONObject(id);
            if (before != null && before.optString("state").equals(item.getString("state"))) return "duplicate";
            // The same event reported as starting soon again, at the same time: nothing new, and a card the user removed stays removed.
            if (before != null && item.getString("kind").equals(MEETING) && before.optLong("startsAt") == item.getLong("startsAt")
                    && before.optString("title").equals(item.getString("title")) && before.optString("text").equals(item.getString("text"))) return "duplicate";
            if (before != null && before.optBoolean("shown")) item.put("shown", true);
            items.put(id, item);
            publish(items, item);
            crowd(items, item.getString("app"));
            save();
            return before == null ? "published" : "updated";
        } catch (Exception failure) {
            System.err.println("Connector Feed card not made: " + failure.getMessage());
            return "failed";
        }
    }

    /**
     * Housekeeping, called now and again: withdraws cards that expired, tries again what could not
     * be published or withdrawn, and withdraws everything when {@code account} is not the account
     * the cards were made for. A null account (signed out, or unknown while offline) changes nothing.
     */
    synchronized void tend(String account) {
        try {
            JSONObject items = load(account).getJSONObject("items");
            long now = clock.now();
            boolean changed = false;
            for (String id : keys(items)) {
                JSONObject item = items.getJSONObject(id);
                String pending = item.optString("pending");
                if (pending.equals("retract") || item.optLong("expiresAt") <= now) {
                    retract(items, item);
                    changed = true;
                } else if (pending.equals("publish")) {
                    publish(items, item);
                    changed = true;
                }
            }
            if (changed) save();
        } catch (Exception failure) {
            System.err.println("Connector Feed cards not tended: " + failure.getMessage());
        }
    }

    /** Withdraws the cards of {@code app}; of one trigger of it when {@code trigger} is given. */
    synchronized void forget(String account, String app, String trigger) {
        try {
            JSONObject items = load(account).getJSONObject("items");
            boolean changed = false;
            for (String id : keys(items)) {
                JSONObject item = items.getJSONObject(id);
                if (!item.optString("app").equals(app) || trigger != null && !trigger.equalsIgnoreCase(item.optString("trigger"))) continue;
                retract(items, item);
                changed = true;
            }
            if (changed) save();
        } catch (Exception failure) {
            System.err.println("Connector Feed cards not withdrawn: " + failure.getMessage());
        }
    }

    /** The account's tracked items, newest first: what each card is about, never its text. */
    synchronized JSONArray list(String account) throws Exception {
        JSONObject items = load(account).getJSONObject("items");
        List<JSONObject> rows = new ArrayList<>();
        for (String id : keys(items)) {
            JSONObject item = items.getJSONObject(id);
            if (item.optString("pending").equals("retract")) continue;
            JSONObject row = new JSONObject().put("cardId", id).put("id", item.optString("app")).put("trigger", item.optString("trigger"))
                    .put("kind", item.optString("kind")).put("title", item.optString("title")).put("updatedAt", item.optLong("updatedAt"))
                    .put("expiresAt", item.optLong("expiresAt")).put("published", item.optBoolean("shown"));
            if (item.optLong("startsAt") > 0) row.put("startsAt", item.optLong("startsAt"));
            rows.add(row);
        }
        rows.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        return new JSONArray(rows);
    }

    // ---------------------------------------------------------------- the Home Feed

    private void publish(JSONObject items, JSONObject item) throws Exception {
        item.put("pending", "publish");
        try {
            feed.call("feed/publish", new JSONObject().put("card", card(item)));
            item.put("pending", "").put("shown", true);
        } catch (Refused refused) {
            // The same card would be refused again: the item is dropped rather than tried forever.
            if (FINAL_CODES.contains(refused.code)) items.remove(item.getString("cardId"));
            System.err.println("Connector Feed card refused: " + refused.code);
        } catch (Exception unavailable) {
            System.err.println("Connector Feed card not published: " + unavailable.getMessage());
        }
    }

    private void retract(JSONObject items, JSONObject item) throws Exception {
        String id = item.getString("cardId");
        // A card that never reached the Feed has nothing to withdraw.
        if (!item.optBoolean("shown")) {
            items.remove(id);
            return;
        }
        try {
            feed.call("feed/retract", new JSONObject().put("id", id));
            items.remove(id);
        } catch (Refused refused) {
            // Already gone (the Feed was reset), or not ours to withdraw: nothing is left to do.
            items.remove(id);
        } catch (Exception unavailable) {
            item.put("pending", "retract");
            System.err.println("Connector Feed card not withdrawn: " + unavailable.getMessage());
        }
    }

    /** At most {@link #PER_APP} cards an app: the ones updated longest ago give way. */
    private void crowd(JSONObject items, String app) throws Exception {
        List<JSONObject> own = new ArrayList<>();
        for (String id : keys(items)) {
            JSONObject item = items.getJSONObject(id);
            if (item.optString("app").equals(app) && !item.optString("pending").equals("retract")) own.add(item);
        }
        own.sort((a, b) -> Long.compare(a.optLong("updatedAt"), b.optLong("updatedAt")));
        for (int index = 0; index < own.size() - PER_APP; index++) retract(items, own.get(index));
    }

    // ---------------------------------------------------------------- an event's item

    /**
     * What one event says about its thread, conversation, event or page: the fields a card shows,
     * the card's ID (the same for every event about the same thing) and when it expires; or
     * {@code {skip: reason}} for an event that makes no card.
     */
    JSONObject item(JSONObject event, long now) throws Exception {
        String trigger = event.optString("trigger").toUpperCase(Locale.ROOT), app = event.optString("app");
        if (!TRIGGERS.contains(trigger) || !app.matches("[a-z][a-z0-9-]{1,39}")) return skip("not_a_feed_trigger");
        JSONObject data = event.opt("payload") instanceof JSONObject object ? object : new JSONObject();
        long received = event.optLong("receivedAt") > 0 ? event.optLong("receivedAt") : now;
        String key, kind, title, who = "", text = "", link = "";
        long startsAt = 0, expiresAt = received + MESSAGE_MS;
        switch (trigger) {
            case GMAIL_MESSAGE: {
                JSONArray labels = data.optJSONArray("label_ids") != null ? data.optJSONArray("label_ids") : data.optJSONArray("labelIds");
                if (labels != null && labels.length() > 0) {
                    boolean inbox = false;
                    for (int index = 0; index < labels.length(); index++) {
                        String label = labels.optString(index).toUpperCase(Locale.ROOT);
                        if (GMAIL_UNWANTED.contains(label)) return skip("filtered");
                        inbox |= label.equals("INBOX");
                    }
                    if (!inbox) return skip("filtered");
                }
                kind = EMAIL;
                key = text(data, "thread_id", "threadId", "message_id", "messageId", "id");
                title = text(data, "subject", "preview.subject");
                who = sender(text(data, "sender", "from"));
                text = text(data, "preview.body", "snippet", "message_text");
                if (key.matches("[0-9a-fA-F]{8,32}")) link = "https://mail.google.com/mail/#all/" + key;
                break;
            }
            case SLACK_DM: {
                if (SLACK_NOT_A_MESSAGE.contains(text(data, "subtype"))) return skip("filtered");
                kind = MESSAGE;
                key = text(data, "channel", "channel_id", "channel.id");
                who = text(data, "user_name", "username", "user_profile.real_name", "user_profile.display_name", "user.real_name", "user.name");
                text = text(data, "text", "message", "message.text");
                title = "";
                String team = text(data, "team_id", "team");
                if (key.matches("[A-Z0-9]{6,20}")) link = "https://slack.com/app_redirect?channel=" + key + (team.matches("[A-Z0-9]{6,20}") ? "&team=" + team : "");
                break;
            }
            case CALENDAR_SOON: {
                kind = MEETING;
                key = text(data, "event_id", "eventId", "id", "event.id");
                title = text(data, "summary", "title", "event.summary");
                text = text(data, "location", "event.location");
                startsAt = instant(text(data, "start_time", "start_timestamp", "start.dateTime", "start.date_time", "start.date", "start", "startTime", "event.start.dateTime"));
                long endsAt = instant(text(data, "end_time", "end.dateTime", "end.date_time", "end", "endTime", "event.end.dateTime"));
                expiresAt = endsAt > startsAt && startsAt > 0 ? endsAt : startsAt > 0 ? startsAt + MEETING_AFTER_START_MS : received + MEETING_UNKNOWN_MS;
                link = https(text(data, "html_link", "htmlLink", "event_url", "event.htmlLink"));
                break;
            }
            default: {
                kind = PAGE;
                key = text(data, "id", "page_id", "page.id");
                title = text(data, "title", "page.title", "name");
                if (title.isEmpty()) title = notionTitle(data.optJSONObject("properties") != null ? data.optJSONObject("properties")
                        : data.optJSONObject("page") == null ? null : data.optJSONObject("page").optJSONObject("properties"));
                text = text(data, "workspace_name");
                link = https(text(data, "url", "page.url"));
                // The event names the page only by ID, which is enough for its address.
                if (link.isEmpty() && key.matches("[0-9a-fA-F-]{32,36}")) link = "https://www.notion.so/" + key.replace("-", "");
                break;
            }
        }
        if (key.isEmpty() || key.length() > 256) return skip("no_id");
        if (expiresAt <= now) return skip("expired");
        title = cut(title, 120);
        text = cut(text.replaceAll("<[^>]{0,300}>", " "), 200);
        who = cut(who, 60);
        if (OneTimeCodeFilter.matches(title) || OneTimeCodeFilter.matches(text)) return skip("one_time_code");
        return new JSONObject().put("cardId", PREFIX + app + "." + digest(trigger + "\n" + key)).put("app", app)
                .put("appName", cut(event.optString("appName", app), 40)).put("trigger", trigger).put("kind", kind).put("key", key)
                .put("state", event.optString("eventId")).put("title", title).put("who", who).put("text", text).put("link", link)
                .put("startsAt", startsAt).put("updatedAt", now).put("expiresAt", expiresAt);
    }

    private static JSONObject skip(String reason) throws Exception {
        return new JSONObject().put("skip", reason);
    }

    /** The first of {@code paths} (dots step into objects) that holds a non-blank text or a number. */
    private static String text(JSONObject data, String... paths) {
        for (String path : paths) {
            Object value = data;
            for (String step : path.split("\\.")) value = value instanceof JSONObject object ? object.opt(step) : null;
            if (value instanceof String string && !string.isBlank()) return string.trim();
            if (value instanceof Number number && number.doubleValue() == Math.rint(number.doubleValue())) return Long.toString(number.longValue());
        }
        return "";
    }

    /** The name in {@code Ada Lovelace <ada@example.com>}; the address when there is no name. */
    private static String sender(String raw) {
        int open = raw.lastIndexOf('<');
        String name = open > 0 ? raw.substring(0, open) : raw.replaceAll("[<>]", "");
        return name.replace("\"", "").trim();
    }

    /** A Notion page's title: the one property of type title, as plain text. */
    private static String notionTitle(JSONObject properties) {
        if (properties == null) return "";
        for (Iterator<String> names = properties.keys(); names.hasNext(); ) {
            JSONObject property = properties.optJSONObject(names.next());
            JSONArray parts = property == null ? null : property.optJSONArray("title");
            if (parts == null) continue;
            StringBuilder title = new StringBuilder();
            for (int index = 0; index < parts.length(); index++) {
                JSONObject part = parts.optJSONObject(index);
                if (part == null) continue;
                JSONObject plain = part.optJSONObject("text");
                title.append(part.optString("plain_text", plain == null ? "" : plain.optString("content")));
            }
            if (title.length() > 0) return title.toString();
        }
        return "";
    }

    /** Epoch milliseconds of an RFC 3339 time, a bare date (the start of that day here) or epoch seconds; 0 when it is none. */
    private long instant(String value) {
        if (value.isEmpty()) return 0;
        try {
            return OffsetDateTime.parse(value).toInstant().toEpochMilli();
        } catch (Exception notAnOffsetTime) {
            // Tried as the other forms below.
        }
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (Exception notAnInstant) {
            // Tried as the other forms below.
        }
        try {
            return LocalDate.parse(value).atStartOfDay(zone).toInstant().toEpochMilli();
        } catch (Exception notADate) {
            // Tried as a number below.
        }
        if (value.matches("[0-9]{9,13}")) {
            long number = Long.parseLong(value);
            return number < 100_000_000_000L ? number * 1000 : number;
        }
        return 0;
    }

    private static String https(String url) {
        return url.startsWith("https://") && url.length() <= 2000 && !url.matches(".*[\\s\\p{Cntrl}].*") ? url : "";
    }

    private static String digest(String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (int index = 0; index < 10; index++) hex.append(String.format(Locale.ROOT, "%02x", hash[index]));
        return hex.toString();
    }

    /** One line of at most {@code max} UTF-16 units, ending in "…" when cut; a cut never splits a surrogate pair. */
    static String cut(String value, int max) {
        String plain = value == null ? "" : value.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        if (plain.length() <= max) return plain;
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(plain.charAt(end - 1))) end--;
        return plain.substring(0, end).trim() + "…";
    }

    // ---------------------------------------------------------------- an item's card

    /** The card of one item, in the Home Feed's {@code taku.feed-card/1} form with a {@code taku-feed-1} body. */
    JSONObject card(JSONObject item) throws Exception {
        boolean zh = "zh".equals(language.get());
        String kind = item.getString("kind"), app = item.getString("appName"), key = item.getString("key");
        String who = item.optString("who"), text = item.optString("text"), link = item.optString("link"), title = item.optString("title");
        long startsAt = item.optLong("startsAt");
        String heading, detail = "", quoteLabel = "", trailing = "", glyph = "chat", goLabel, prompt;
        double rank = RANK_MESSAGE;
        switch (kind) {
            case EMAIL:
                if (who.isEmpty()) who = zh ? "有人" : "Someone";
                heading = title.isEmpty() ? (zh ? "（无主题）" : "(No subject)") : title;
                quoteLabel = zh ? "来自 " + who : "From " + who;
                trailing = who;
                goLabel = zh ? "问 Taku" : "Ask Taku";
                prompt = zh
                        ? "用 " + app + " 连接器读取这个邮件会话（会话 ID " + key + "）的最新邮件，告诉我需要我做什么；如果需要回复，帮我起草。主题：" + heading + "。发件人：" + who + "。"
                        : "Read the latest message in this " + app + " thread (thread ID " + key + ") with the " + app
                                + " connector, then tell me what it needs from me and draft a reply if one is needed. Subject: " + heading + ". From: " + who + ".";
                break;
            case MESSAGE:
                // The service names the sender only by ID: the card does not guess a name.
                heading = who.isEmpty() ? (zh ? "新私信" : "New direct message") : zh ? who + " 发来私信" : "Direct message from " + who;
                quoteLabel = who.isEmpty() ? app : who;
                goLabel = zh ? "问 Taku" : "Ask Taku";
                prompt = zh
                        ? "用 " + app + " 连接器读取这个私信会话（频道 " + key + "）最近的消息，告诉我是谁发的、哪些需要回复，并帮我起草。"
                        : "Read the recent messages of this direct-message conversation in " + app + " (channel " + key + ") with the " + app
                                + " connector, then tell me who wrote, what needs an answer, and draft one.";
                break;
            case MEETING: {
                rank = RANK_MEETING;
                glyph = "pin";
                heading = title.isEmpty() ? (zh ? "即将开始的日程" : "Upcoming event") : title;
                String when = startsAt > 0 ? clock(startsAt, item.optLong("updatedAt")) : "";
                trailing = when;
                detail = when.isEmpty() ? (zh ? "即将开始" : "Starting soon") : zh ? when + " 开始" : "Starts at " + when;
                if (!text.isEmpty()) detail += " · " + text;
                goLabel = zh ? "帮我准备" : "Help me prepare";
                prompt = zh
                        ? "帮我为这个日程做准备：" + heading + (when.isEmpty() ? "" : "，" + when + " 开始") + (text.isEmpty() ? "" : "，地点 " + text)
                                + "。先用 " + app + " 连接器查看日程详情（日程 ID " + key + "），再告诉我需要准备什么。"
                        : "Help me prepare for this event: " + heading + (when.isEmpty() ? "" : ", starting at " + when) + (text.isEmpty() ? "" : ", at " + text)
                                + ". Read its details with the " + app + " connector first (event ID " + key + "), then tell me what I should have ready.";
                text = "";
                break;
            }
            default:
                rank = RANK_PAGE;
                glyph = "list";
                heading = title.isEmpty() ? (zh ? "新页面" : "New page") : title;
                detail = (zh ? app + " 中新建了页面" : "New page in " + app) + (text.isEmpty() ? "" : " · " + text);
                goLabel = zh ? "帮我总结" : "Summarize it";
                prompt = zh
                        ? "用 " + app + " 连接器读取这个新页面（页面 ID " + key + "），告诉我它的标题并为我总结。"
                        : "Read this new " + app + " page with the " + app + " connector (page ID " + key + "), then tell me its title and summarize it.";
                text = "";
                break;
        }
        JSONObject elements = new JSONObject(), header = new JSONObject().put("icon", ICON).put("title", app);
        if (!trailing.isEmpty()) header.put("trailing", cut(trailing, 16));
        List<String> children = new ArrayList<>(List.of("header", "title"));
        elements.put("header", node("AppHeader", header));
        elements.put("title", node("Text", new JSONObject().put("text", heading).put("variant", "body-lg-medium").put("tone", "primary").put("lines", 2)));
        if (!detail.isEmpty()) {
            elements.put("detail", node("Text", new JSONObject().put("text", cut(detail, 120)).put("variant", "body-md").put("tone", "tertiary").put("lines", 2)));
            children.add("detail");
        }
        if (!text.isEmpty()) {
            elements.put("quote", node("Inset", new JSONObject(), "quoted"));
            elements.put("quoted", node("Column", new JSONObject().put("gap", 4).put("padding", 12), "from", "incoming"));
            elements.put("from", node("Text", new JSONObject().put("text", cut(quoteLabel, 24)).put("variant", "body-sm-medium").put("tone", "tertiary")));
            elements.put("incoming", node("Text", new JSONObject().put("text", text).put("variant", "body-md").put("tone", "secondary").put("lines", 4)));
            children.add("quote");
        }
        JSONObject actions = new JSONObject();
        String first = link.isEmpty() ? "hide" : "open";
        if (link.isEmpty()) actions.put("hide", action(zh ? "隐藏" : "Hide", new JSONObject().put("type", "dismiss")));
        else actions.put("open", action(zh ? "打开" : "Open", new JSONObject().put("type", "open-url").put("url", link)));
        actions.put("go", action(goLabel, new JSONObject().put("type", "ask-taku").put("prompt", prompt)));
        elements.put(first, button(actions.getJSONObject(first).getString("label"), "secondary", false, first));
        elements.put("go", button(goLabel, "primary", true, "go"));
        elements.put("buttons", node("Row", new JSONObject().put("gap", 8), first, "go"));
        children.add("buttons");
        elements.put("card", node("Column", new JSONObject().put("gap", 12), children.toArray(new String[0])));
        long updated = item.optLong("updatedAt");
        String summary = cut((kind.equals(EMAIL) ? who + ": " : "") + heading + (detail.isEmpty() ? "" : " · " + detail), 200);
        return new JSONObject().put("schema", SCHEMA).put("id", item.getString("cardId"))
                .put("source", new JSONObject().put("id", "agent").put("app", app).put("icon", ICON))
                .put("layout", new JSONObject().put("span", "full").put("surface", "card"))
                // A small share of the time keeps the newest of a kind on top, as Taku Memory's cards do.
                .put("rank", rank + updated * 1e-14).put("createdAt", updated).put("expiresAt", item.getLong("expiresAt")).put("pinned", false)
                .put("summary", summary)
                .put("pin", new JSONObject().put("label", cut(app, 24)).put("detail", cut(heading, 32)).put("icon", new JSONObject().put("kind", "pixel").put("glyph", glyph)))
                .put("ui", new JSONObject().put("catalog", CATALOG).put("state", new JSONObject())
                        .put("spec", new JSONObject().put("root", "card").put("elements", elements)))
                .put("actions", actions);
    }

    /** {@code 14:30} for a time on the day the card was made, {@code 6/18 14:30} for another day. */
    private String clock(long at, long made) {
        ZonedDateTime time = Instant.ofEpochMilli(at).atZone(zone);
        boolean sameDay = time.toLocalDate().equals(Instant.ofEpochMilli(made).atZone(zone).toLocalDate());
        return time.format(DateTimeFormatter.ofPattern(sameDay ? "HH:mm" : "M/d HH:mm", Locale.ROOT));
    }

    private static JSONObject node(String type, JSONObject props, String... children) throws Exception {
        JSONArray list = new JSONArray();
        for (String child : children) list.put(child);
        return new JSONObject().put("type", type).put("props", props).put("children", list);
    }

    private static JSONObject button(String label, String variant, boolean sparkle, String actionId) throws Exception {
        JSONObject props = new JSONObject().put("label", cut(label, 32)).put("variant", variant).put("flex", 1);
        if (sparkle) props.put("icon", "sparkle");
        return node("Button", props).put("on", new JSONObject().put("press",
                new JSONObject().put("action", "dispatch").put("params", new JSONObject().put("actionId", actionId))));
    }

    private static JSONObject action(String label, JSONObject intent) throws Exception {
        return new JSONObject().put("label", cut(label, 32)).put("intent", intent);
    }

    // ---------------------------------------------------------------- what is kept

    /**
     * The account's items. Another account's are withdrawn first and never shown to this one; a
     * null account reads whatever is kept without changing whose it is.
     */
    private JSONObject load(String account) throws Exception {
        if (state == null) {
            try {
                File file = new File(directory, "feed.json");
                if (file.isFile()) state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            } catch (Exception unreadable) {
                // Starts empty: cards left behind expire in the Feed by themselves.
            }
            if (state == null || state.optJSONObject("items") == null) state = new JSONObject().put("account", account == null ? "" : account).put("items", new JSONObject());
        }
        if (account != null && !account.equals(state.optString("account"))) {
            JSONObject items = state.getJSONObject("items");
            for (String id : keys(items)) retract(items, items.getJSONObject(id));
            // What could not be withdrawn now stays listed for withdrawal only.
            state.put("account", account);
            save();
        }
        return state;
    }

    private static List<String> keys(JSONObject object) {
        List<String> keys = new ArrayList<>();
        for (Iterator<String> names = object.keys(); names.hasNext(); ) keys.add(names.next());
        java.util.Collections.sort(keys);
        return keys;
    }

    private void save() throws IOException {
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
            Files.write(temp, state.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(temp, root.resolve("feed.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
