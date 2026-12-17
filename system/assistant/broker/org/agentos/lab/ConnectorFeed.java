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
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The tracked items and Home Feed cards of automatic reminders. The Feed agent ({@link FeedAgent})
 * decides what deserves a card and designs it; this class decides when the card is shown and when it
 * goes, by fixed time windows per card kind ({@link #KINDS}), and keeps its lifecycle: published,
 * replaced, scheduled for later, expired, withdrawn, removed by the user.
 *
 * <p>A tracked item is one thing in one app (an email thread, an event, a conversation, a page),
 * keyed {@code <app id>:<the app's own ID>}. An item has at most one card, whose ID comes from the
 * item, so a later state of the item replaces its card. A card the user removed or marked done does
 * not come back for the same state. What the user does with a card is read back from the Home
 * Feed's event stream and kept ({@link #actions}); nothing is learned from it yet.
 *
 * <p>Everything belongs to one Taku account ({@code feed.json}, owner-only). Another account signing
 * in withdraws every card first.
 */
final class ConnectorFeed {
    /** The Home Feed: {@code feed/publish}, {@code feed/retract}, and its event stream. */
    interface Feed {
        JSONObject call(String method, JSONObject argument) throws Exception;

        /** The event stream's NDJSON text for {@code query} ({@code after=...&cardIdPrefix=...}), without following. */
        String events(String query) throws Exception;
    }

    /** The Home Feed answered and refused, with its code ({@code INVALID_CARD}, {@code NOT_FOUND}, ...). */
    static final class Refused extends IOException {
        final String code;

        Refused(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** A request the agent can correct: the code and what to change, returned to it as the tool's answer. */
    static final class Rejected extends IllegalArgumentException {
        final String code;

        Rejected(String code, String message) {
            super(code + ": " + message);
            this.code = code;
        }
    }

    /** One card kind: what it is for and its time window, fixed in code. */
    record Kind(String name, String purpose, double base, String appears, String expires) {}

    static final long MINUTE = 60_000L, HOUR = 60 * MINUTE, DAY = 24 * HOUR;
    /** No card stays longer than this, whatever its kind. */
    static final long MAX_LIFE = 48 * HOUR;
    static final String MEETING = "meeting", SCHEDULE_CHANGE = "schedule_change", REPLY_NEEDED = "reply_needed", DEADLINE = "deadline",
            DIGEST = "digest", UPDATE = "update", SUGGESTION = "suggestion";
    static final Map<String, Kind> KINDS = new LinkedHashMap<>();
    static {
        kind(MEETING, "An event about to start, or time to leave for it", 0.9,
                "60 minutes before it starts, or at leaveAt when given (at most 3 hours before)", "when it ends; 30 minutes after it starts without an end");
        kind(SCHEDULE_CHANGE, "An event cancelled, moved or relocated", 0.85, "now", "1 hour after its (original) start; at most 24 hours");
        kind(REPLY_NEEDED, "A message that needs the user's answer or action", 0.8, "now", "2 hours after dueAt; 24 hours without dueAt");
        kind(DEADLINE, "Something due at a time (a task, a bill, an application)", 0.75, "24 hours before dueAt", "2 hours after dueAt");
        kind(DIGEST, "Several items summarised on one card (the daily digest)", 0.6, "now", "the next 08:00 at least 1 hour away");
        kind(UPDATE, "News worth a look (a comment, a share, an assignment, a recording ready)", 0.5, "now", "24 hours");
        kind(SUGGESTION, "A suggestion", 0.4, "now", "12 hours");
    }

    private static void kind(String name, String purpose, double base, String appears, String expires) {
        KINDS.put(name, new Kind(name, purpose, base, appears, expires));
    }

    static final Set<String> DISPOSITIONS = Set.of("card", "digest", "track", "ignore");
    /** Components of the Home Feed's {@code taku-feed-1} catalog (system/agent-app/src/feed/feedCatalog.ts). */
    static final Set<String> COMPONENTS = Set.of("Column", "Row", "Spacer", "Text", "Value", "Icon", "AppHeader", "CornerTag", "Inset",
            "MessageQuote", "Button", "IconButton", "Tags", "Segmented", "ProductImage", "Image", "Avatar", "Checklist", "ProgressBar",
            "ArcGauge", "MapRoute", "OptionRow", "MediaStack", "SlideToAct", "Pager", "Cover", "Chip", "Switch", "LevelTrack", "Timeline",
            "FlightRoute", "Link", "Dots");
    static final Set<String> INTENTS = Set.of("ask-taku", "open-app", "open-url", "dismiss", "none");
    static final String PREFIX = "rec.connector.", ICON = "asset:feed/icons/sparkle-8.svg";
    static final int MAX_ELEMENTS = 96, MAX_CARD_CHARS = 100_000, MAX_ACTIONS_KEPT = 500, MAX_ITEMS = 1000;
    /** An item with no live card that has not changed for this long is forgotten. */
    static final long ITEM_RETENTION = 7 * DAY;

    private final File directory;
    private final Feed feed;
    private final Connectors.Clock clock;
    private final Supplier<ZoneId> zone;
    private JSONObject state;

    ConnectorFeed(File directory, Feed feed, Connectors.Clock clock, Supplier<ZoneId> zone) {
        this.directory = directory;
        this.feed = feed;
        this.clock = clock;
        this.zone = zone;
    }

    // ---------------------------------------------------------------- tracked items

    /**
     * Records what the agent judged about one item: {@code item} (key), {@code title}, {@code summary},
     * {@code state} (what changed it last, e.g. the newest message's ID), {@code disposition}
     * ({@code card}, {@code digest} for the daily digest, {@code track} to keep without a card,
     * {@code ignore}), and optional {@code startsAt}, {@code endsAt}, {@code dueAt} and
     * {@code nextCheckAt} (when to judge it again, at most 30 days ahead).
     */
    synchronized JSONObject track(String account, JSONObject args) throws Exception {
        long now = clock.now();
        JSONObject items = load(account).getJSONObject("items");
        JSONObject item = upsert(items, args, now);
        if (item.optString("disposition").equals("ignore") && !item.optString("cardId").isEmpty()) withdraw(item.getString("cardId"));
        save();
        return view(item, now);
    }

    private JSONObject upsert(JSONObject items, JSONObject args, long now) throws Exception {
        String key = itemKey(args.optString("item"));
        String disposition = args.optString("disposition", "track");
        if (!DISPOSITIONS.contains(disposition)) throw new Rejected("INVALID_DISPOSITION", "disposition is one of " + DISPOSITIONS);
        long check = -1;
        if (args.has("nextCheckAt")) {
            check = args.isNull("nextCheckAt") ? 0 : time(args.opt("nextCheckAt"), "nextCheckAt");
            if (check != 0 && (check <= now || check > now + 30 * DAY)) throw new Rejected("INVALID_TIME", "nextCheckAt is in the next 30 days");
        }
        JSONObject item = items.optJSONObject(key);
        if (item == null) {
            if (items.length() >= MAX_ITEMS) prune(items, now, true);
            item = new JSONObject().put("item", key).put("app", key.substring(0, key.indexOf(':'))).put("createdAt", now).put("revision", 0)
                    .put("removedStates", new JSONArray());
            items.put(key, item);
        }
        item.put("disposition", disposition).put("updatedAt", now).put("revision", item.optLong("revision") + 1).put("judgedDay", day(now));
        for (String field : new String[] {"title", "summary"}) if (args.has(field)) item.put(field, cut(args.optString(field), field.equals("title") ? 160 : 400));
        if (args.has("state")) item.put("state", cut(args.optString("state"), 200));
        item.put("judgedState", item.optString("state"));
        if (args.has("kind")) item.put("kind", cut(args.optString("kind"), 40));
        for (String field : new String[] {"startsAt", "endsAt", "dueAt"}) if (args.has(field)) item.put(field, time(args.opt(field), field));
        if (check >= 0) item.put("nextCheckAt", check);
        return item;
    }

    /** Open items, newest first; ignored items without a card are left out. */
    synchronized JSONArray items(String account, int limit) throws Exception {
        long now = clock.now();
        JSONObject items = load(account).getJSONObject("items");
        List<JSONObject> rows = new ArrayList<>();
        for (String key : keys(items)) {
            JSONObject item = items.getJSONObject(key);
            if (item.optString("disposition").equals("ignore") && item.optString("cardId").isEmpty()) continue;
            rows.add(view(item, now));
        }
        rows.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        return new JSONArray(rows.subList(0, Math.min(rows.size(), limit)));
    }

    private JSONObject view(JSONObject item, long now) throws Exception {
        JSONObject view = new JSONObject();
        for (String field : new String[] {"item", "app", "kind", "title", "summary", "state", "disposition", "cardId"})
            if (!item.optString(field).isEmpty()) view.put(field, item.getString(field));
        for (String field : new String[] {"startsAt", "endsAt", "dueAt", "nextCheckAt"})
            if (item.optLong(field) > 0) view.put(field, Instant.ofEpochMilli(item.getLong(field)).toString());
        view.put("judgedToday", day(now).equals(item.optString("judgedDay"))).put("updatedAt", item.optLong("updatedAt")).put("revision", item.optLong("revision"));
        JSONArray removed = item.optJSONArray("removedStates");
        if (removed != null && removed.length() > 0) view.put("removedByUserInStates", removed);
        return view;
    }

    // ---------------------------------------------------------------- cards

    /**
     * Publishes (or schedules) the card of one item. The agent gives {@code item}, {@code kind},
     * {@code score} (0 to 1), {@code title}, {@code summary}, the card's {@code spec}, {@code uiState}
     * and {@code actions} in {@code taku-feed-1} form, an optional {@code pin}, the item's
     * {@code state}, and the times its kind needs. When the card is shown and when it expires come
     * from {@link #window}.
     */
    synchronized JSONObject publish(String account, JSONObject args) throws Exception {
        long now = clock.now();
        JSONObject items = load(account).getJSONObject("items");
        String key = itemKey(args.optString("item"));
        String kind = args.optString("kind");
        if (!KINDS.containsKey(kind) || kind.equals(DIGEST)) throw new Rejected("INVALID_KIND", "kind is one of " + without(KINDS.keySet(), DIGEST) + "; the digest action makes the daily digest");
        JSONObject existing = items.optJSONObject(key);
        String stateValue = cut(args.optString("state", existing == null ? "" : existing.optString("state")), 200);
        if (existing != null && contains(existing.optJSONArray("removedStates"), stateValue))
            throw new Rejected("REMOVED_BY_USER", "the user removed this item's card in this state; publish again only when the item changes");
        JSONObject anchors = new JSONObject();
        for (String field : new String[] {"startsAt", "endsAt", "dueAt", "leaveAt"}) {
            if (args.has(field)) anchors.put(field, time(args.opt(field), field));
            else if (existing != null && existing.optLong(field) > 0) anchors.put(field, existing.getLong(field));
        }
        long[] window = window(kind, anchors, now);
        String app = key.substring(0, key.indexOf(':'));
        String cardId = PREFIX + app + "." + digest(key);
        JSONObject card = envelope(cardId, appName(app), kind, args, window, now);
        JSONObject trackArgs = new JSONObject(args.toString()).put("disposition", "card").put("state", stateValue);
        for (String field : new String[] {"spec", "uiState", "actions", "pin", "score", "leaveAt"}) trackArgs.remove(field);
        JSONObject item = upsert(items, trackArgs, now);
        item.put("cardId", cardId).put("kind", kind);
        return place(key, app, cardId, kind, stateValue, card, window, now);
    }

    /**
     * The daily digest: one card for several items ({@code items}, keys of tracked items), with the
     * agent's {@code title}, {@code summary}, {@code spec}, {@code uiState} and {@code actions}. One
     * digest a day; publishing it again the same day replaces it.
     */
    synchronized JSONObject digestCard(String account, JSONObject args) throws Exception {
        long now = clock.now();
        JSONObject items = load(account).getJSONObject("items");
        JSONArray covered = args.optJSONArray("items");
        if (covered == null || covered.length() == 0 || covered.length() > 50) throw new Rejected("INVALID_ITEMS", "items lists 1 to 50 tracked item keys");
        List<String> keys = new ArrayList<>();
        for (int index = 0; index < covered.length(); index++) {
            String key = itemKey(covered.optString(index));
            if (!items.has(key)) throw new Rejected("UNKNOWN_ITEM", key + " is not tracked; track it first");
            keys.add(key);
        }
        long[] window = window(DIGEST, new JSONObject(), now);
        String cardId = PREFIX + "digest." + day(now).replace("-", "");
        JSONObject card = envelope(cardId, "Taku", DIGEST, args, window, now);
        for (String key : keys) items.getJSONObject(key).put("disposition", "digest").put("digestCard", cardId).put("updatedAt", now).put("judgedDay", day(now));
        return place("digest:" + day(now), "digest", cardId, DIGEST, day(now), card, window, now).put("items", keys.size());
    }

    /** Takes an item's card down ({@code item}), or one card by its ID ({@code cardId}). {@code ignore:true} also stops tracking the item. */
    synchronized JSONObject retract(String account, JSONObject args) throws Exception {
        JSONObject root = load(account);
        String cardId = args.optString("cardId");
        if (cardId.isEmpty()) {
            JSONObject item = root.getJSONObject("items").optJSONObject(itemKey(args.optString("item")));
            if (item == null) throw new Rejected("UNKNOWN_ITEM", "no such tracked item");
            cardId = item.optString("cardId");
            if (args.optBoolean("ignore")) item.put("disposition", "ignore");
        }
        if (cardId.isEmpty() || !root.getJSONObject("cards").has(cardId)) throw new Rejected("NO_CARD", "this item has no card");
        withdraw(cardId);
        save();
        return new JSONObject().put("cardId", cardId).put("retracted", true);
    }

    /** Cards on the Feed or waiting to be shown, with their times and scores; never their text beyond the pin's line. */
    synchronized JSONArray cards(String account) throws Exception {
        long now = clock.now();
        JSONObject cards = load(account).getJSONObject("cards");
        List<JSONObject> rows = new ArrayList<>();
        for (String id : keys(cards)) {
            JSONObject card = cards.getJSONObject(id);
            if (card.optString("pending").equals("retract")) continue;
            JSONObject pin = card.optJSONObject("card") == null ? null : card.getJSONObject("card").optJSONObject("pin");
            rows.add(new JSONObject().put("cardId", id).put("item", card.optString("item")).put("app", card.optString("app"))
                    .put("kind", card.optString("kind")).put("line", pin == null ? "" : pin.optString("detail"))
                    .put("score", card.optDouble("score")).put("rank", card.optDouble("rank")).put("createdAt", card.optLong("createdAt"))
                    .put("showFrom", card.optLong("showFrom")).put("expiresAt", card.optLong("expiresAt"))
                    .put("shown", card.optBoolean("shown")).put("waiting", !card.optBoolean("shown") && card.optLong("showFrom") > now)
                    .put("refused", card.optString("refused")));
        }
        rows.sort((a, b) -> Double.compare(b.optDouble("rank"), a.optDouble("rank")));
        return new JSONArray(rows);
    }

    /** What happened to the cards, newest first: {@code published}, {@code opened}, {@code asked}, {@code done}, {@code removed}, {@code pinned}. */
    synchronized JSONArray actions(String account, int limit) throws Exception {
        JSONArray actions = load(account).getJSONArray("actions");
        JSONArray out = new JSONArray();
        for (int index = actions.length() - 1; index >= 0 && out.length() < limit; index--) out.put(actions.get(index));
        return out;
    }

    private JSONObject place(String key, String app, String cardId, String kind, String stateValue, JSONObject card, long[] window, long now) throws Exception {
        JSONObject cards = state.getJSONObject("cards");
        JSONObject before = cards.optJSONObject(cardId);
        JSONObject entry = new JSONObject().put("cardId", cardId).put("item", key).put("app", app).put("kind", kind).put("state", stateValue)
                .put("score", card.getDouble("score")).put("rank", card.getDouble("rank")).put("createdAt", now)
                .put("showFrom", window[0]).put("expiresAt", window[1]).put("card", card)
                .put("shown", before != null && before.optBoolean("shown")).put("pending", "");
        cards.put(cardId, entry);
        if (window[0] <= now) show(entry);
        else if (entry.optBoolean("shown")) {
            // A card already on the Feed whose new state belongs later comes down until then.
            if (withdrawFromFeed(entry)) entry.put("shown", false);
            else entry.put("pending", "hide");
        }
        if (before == null) record(now, cardId, key, kind, app, "published");
        save();
        JSONObject answer = new JSONObject().put("cardId", cardId).put("showFrom", Instant.ofEpochMilli(window[0]).toString())
                .put("expiresAt", Instant.ofEpochMilli(window[1]).toString()).put("shown", entry.optBoolean("shown"))
                .put("waiting", window[0] > now).put("replaced", before != null).put("rank", entry.getDouble("rank"));
        if (!entry.optString("refused").isEmpty()) answer.put("refusedByFeed", entry.getString("refused"));
        return answer;
    }

    // ---------------------------------------------------------------- time windows

    /**
     * When a card of {@code kind} is shown and when it expires, from its anchors ({@code startsAt},
     * {@code endsAt}, {@code dueAt}, {@code leaveAt}, epoch ms). Every card expires within
     * {@link #MAX_LIFE} of now; one whose window is already over, or begins later than that, is
     * refused so the agent tracks the item instead.
     */
    long[] window(String kind, JSONObject anchors, long now) {
        long start = anchors.optLong("startsAt"), end = anchors.optLong("endsAt"), due = anchors.optLong("dueAt"), leave = anchors.optLong("leaveAt");
        long show, expires;
        switch (kind) {
            case MEETING:
                if (start <= 0) throw new Rejected("MISSING_TIME", "a meeting card needs startsAt");
                show = start - HOUR;
                if (leave > 0 && leave < start && leave >= start - 3 * HOUR) show = Math.min(show, leave);
                expires = end > start ? end : start + 30 * MINUTE;
                break;
            case SCHEDULE_CHANGE:
                show = now;
                // An hour after the original start, however soon that is; a start over an hour ago is over.
                expires = start > 0 ? start + HOUR : now + DAY;
                expires = Math.min(expires, now + DAY);
                break;
            case REPLY_NEEDED:
                show = now;
                expires = due > 0 ? due + 2 * HOUR : now + DAY;
                break;
            case DEADLINE:
                if (due <= 0) throw new Rejected("MISSING_TIME", "a deadline card needs dueAt");
                show = due - DAY;
                expires = due + 2 * HOUR;
                break;
            case DIGEST:
                show = now;
                expires = nextMorning(now + HOUR);
                break;
            case UPDATE:
                show = now;
                expires = now + DAY;
                break;
            case SUGGESTION:
                show = now;
                expires = now + 12 * HOUR;
                break;
            default:
                throw new Rejected("INVALID_KIND", "kind is one of " + KINDS.keySet());
        }
        show = Math.max(show, now);
        if (expires <= now) throw new Rejected("ALREADY_OVER", "this card's time has passed; track or ignore the item");
        if (show >= now + MAX_LIFE) throw new Rejected("TOO_EARLY", "this card would show more than 48 hours from now; track the item with nextCheckAt instead");
        expires = Math.min(expires, show + MAX_LIFE);
        return new long[] {show, expires};
    }

    /** The first 08:00 local time at or after {@code at}. */
    long nextMorning(long at) {
        ZonedDateTime time = Instant.ofEpochMilli(at).atZone(zone.get());
        ZonedDateTime morning = time.toLocalDate().atTime(8, 0).atZone(zone.get());
        if (morning.toInstant().toEpochMilli() < at) morning = morning.plusDays(1);
        return morning.toInstant().toEpochMilli();
    }

    // ---------------------------------------------------------------- the card itself

    /** The Home Feed card ({@code taku.feed-card/1}) from the agent's parts, after checking them. */
    private JSONObject envelope(String cardId, String appName, String kind, JSONObject args, long[] window, long now) throws Exception {
        if (!args.has("score")) throw new Rejected("MISSING_SCORE", "score is a number from 0 to 1");
        double score = args.optDouble("score");
        if (Double.isNaN(score) || score < 0 || score > 1) throw new Rejected("INVALID_SCORE", "score is a number from 0 to 1");
        String title = cut(args.optString("title"), 120), summary = cut(args.optString("summary"), 200);
        if (title.isEmpty() || summary.isEmpty()) throw new Rejected("MISSING_TEXT", "title and summary are required (summary at most 200 characters)");
        JSONObject spec = args.optJSONObject("spec");
        JSONObject uiState = args.has("uiState") ? args.optJSONObject("uiState") : new JSONObject();
        JSONObject actions = args.optJSONObject("actions") == null ? new JSONObject() : args.getJSONObject("actions");
        if (spec == null) throw new Rejected("MISSING_SPEC", "spec is the card body: {root, elements} of taku-feed-1 components");
        List<String> issues = check(spec, uiState, actions);
        if (!issues.isEmpty()) throw new Rejected("INVALID_CARD", String.join("; ", issues.subList(0, Math.min(issues.size(), 8))));
        JSONObject pin = args.optJSONObject("pin");
        if (pin == null) pin = new JSONObject().put("label", cut(appName, 24)).put("detail", cut(title, 32))
                .put("icon", new JSONObject().put("kind", "pixel").put("glyph", glyph(kind)));
        else pin = checkedPin(pin);
        double base = KINDS.get(kind).base(), rank = 1.0 + 0.4 * (0.5 * base + 0.5 * score) + now * 1e-14;
        JSONObject card = new JSONObject().put("schema", "taku.feed-card/1").put("id", cardId)
                .put("source", new JSONObject().put("id", "agent").put("app", cut(appName, 40)).put("icon", ICON))
                .put("layout", new JSONObject().put("span", "full").put("surface", "card"))
                .put("rank", rank).put("score", score).put("kind", kind).put("createdAt", now).put("showAt", window[0]).put("expiresAt", window[1]).put("pinned", false)
                .put("summary", summary).put("pin", pin)
                .put("ui", new JSONObject().put("catalog", "taku-feed-1").put("state", uiState).put("spec", spec))
                .put("actions", actions);
        if (card.toString().length() > MAX_CARD_CHARS) throw new Rejected("CARD_TOO_LARGE", "the card is larger than " + MAX_CARD_CHARS + " characters");
        return card;
    }

    private static String glyph(String kind) {
        return switch (kind) {
            case MEETING, SCHEDULE_CHANGE -> "pin";
            case REPLY_NEEDED -> "chat";
            case DEADLINE -> "lock";
            case DIGEST -> "list";
            default -> "bolt";
        };
    }

    private static JSONObject checkedPin(JSONObject pin) throws Exception {
        JSONObject icon = pin.optJSONObject("icon");
        String label = pin.optString("label"), detail = pin.optString("detail");
        if (label.isEmpty() || label.length() > 24 || detail.length() > 32) throw new Rejected("INVALID_PIN", "pin.label is 1 to 24 characters, pin.detail at most 32");
        if (icon == null || !icon.optString("kind").equals("pixel") || icon.optString("glyph").isEmpty())
            throw new Rejected("INVALID_PIN", "pin.icon is {kind:\"pixel\", glyph}");
        JSONObject out = new JSONObject().put("label", label).put("icon", new JSONObject().put("kind", "pixel").put("glyph", cut(icon.getString("glyph"), 16)));
        if (!detail.isEmpty()) out.put("detail", detail);
        return out;
    }

    /**
     * The checks the task service can make before the Home Feed renders the card: known components,
     * children that exist, no cycle, at most {@link #MAX_ELEMENTS} elements, handlers that dispatch a
     * declared action, actions with a known intent and its fields, label lengths, and no remote
     * address in the body (an image address could carry what the agent read off the device). The
     * Home Feed checks each component's props in full when it renders.
     */
    static List<String> check(JSONObject spec, JSONObject uiState, JSONObject actions) {
        List<String> issues = new ArrayList<>();
        JSONObject elements = spec.optJSONObject("elements");
        String root = spec.optString("root");
        if (elements == null || elements.length() == 0) { issues.add("spec.elements is an object of elements"); return issues; }
        if (elements.length() > MAX_ELEMENTS) issues.add("at most " + MAX_ELEMENTS + " elements");
        if (!elements.has(root)) issues.add("spec.root names an element");
        for (Iterator<String> names = elements.keys(); names.hasNext(); ) {
            String name = names.next();
            JSONObject element = elements.optJSONObject(name);
            if (element == null) { issues.add(name + " is not an object"); continue; }
            String type = element.optString("type");
            if (!COMPONENTS.contains(type)) issues.add(name + ": unknown component " + type);
            if (element.has("props") && element.optJSONObject("props") == null) issues.add(name + ": props is an object");
            JSONArray children = element.optJSONArray("children");
            if (element.has("children") && children == null) issues.add(name + ": children is an array");
            for (int index = 0; children != null && index < children.length(); index++)
                if (!elements.has(children.optString(index))) issues.add(name + ": child " + children.optString(index) + " is not an element");
            JSONObject props = element.optJSONObject("props");
            if (props != null && type.equals("Button") && props.optString("label").length() > 32) issues.add(name + ": Button label at most 32 characters");
            remote(name, props, issues);
            JSONObject on = element.optJSONObject("on");
            for (Iterator<String> events = on == null ? java.util.Collections.emptyIterator() : on.keys(); events.hasNext(); ) {
                JSONObject handler = on.optJSONObject(events.next());
                if (handler == null) continue;
                if (!handler.optString("action").equals("dispatch")) { issues.add(name + ": a handler is {action:\"dispatch\", params:{actionId}}"); continue; }
                JSONObject params = handler.optJSONObject("params");
                String actionId = params == null ? "" : params.optString("actionId");
                if (!actions.has(actionId)) issues.add(name + ": dispatches undeclared action " + actionId);
            }
        }
        if (issues.isEmpty() && cyclic(elements, root, new HashSet<>(), new HashSet<>())) issues.add("the elements form a cycle");
        for (Iterator<String> ids = actions.keys(); ids.hasNext(); ) {
            String id = ids.next();
            JSONObject action = actions.optJSONObject(id), intent = action == null ? null : action.optJSONObject("intent");
            if (action == null || intent == null) { issues.add("actions." + id + " is {label, intent}"); continue; }
            String label = action.optString("label");
            if (label.isEmpty() || label.length() > 32) issues.add("actions." + id + ".label is 1 to 32 characters");
            String type = intent.optString("type");
            if (!INTENTS.contains(type)) issues.add("actions." + id + ".intent.type is one of " + INTENTS);
            if (type.equals("ask-taku") && intent.optString("prompt").isBlank()) issues.add("actions." + id + ": ask-taku needs prompt");
            if (type.equals("open-app") && intent.optString("package").isBlank()) issues.add("actions." + id + ": open-app needs package");
            if (type.equals("open-url") && !intent.optString("url").startsWith("https://")) issues.add("actions." + id + ": open-url needs an https url");
        }
        if (uiState == null) issues.add("uiState is an object");
        return issues;
    }

    /** Props that point at a remote resource are refused; a link the user taps is an action, not a prop. */
    private static void remote(String name, Object value, List<String> issues) {
        if (value instanceof JSONObject object) {
            for (Iterator<String> keys = object.keys(); keys.hasNext(); ) remote(name, object.opt(keys.next()), issues);
        } else if (value instanceof JSONArray array) {
            for (int index = 0; index < array.length(); index++) remote(name, array.opt(index), issues);
        } else if (value instanceof String text && text.matches("(?is)^\\s*(?:https?|ftp|wss?)://.*")) {
            String issue = name + ": no remote addresses in the card body (use asset: icons, or an open-url action)";
            if (!issues.contains(issue)) issues.add(issue);
        }
    }

    private static boolean cyclic(JSONObject elements, String name, Set<String> path, Set<String> done) {
        if (done.contains(name)) return false;
        if (!path.add(name)) return true;
        JSONObject element = elements.optJSONObject(name);
        JSONArray children = element == null ? null : element.optJSONArray("children");
        for (int index = 0; children != null && index < children.length(); index++)
            if (cyclic(elements, children.optString(index), path, done)) return true;
        path.remove(name);
        done.add(name);
        return false;
    }

    // ---------------------------------------------------------------- the Home Feed

    private void show(JSONObject entry) throws Exception {
        try {
            JSONObject card = new JSONObject(entry.getJSONObject("card").toString());
            // The task service's own fields stay here; the Home Feed takes its card format.
            for (String field : new String[] {"score", "kind", "showAt"}) card.remove(field);
            feed.call("feed/publish", new JSONObject().put("card", card));
            entry.put("shown", true).put("pending", "").remove("refused");
        } catch (Refused refused) {
            entry.put("pending", "refused").put("refused", refused.code);
            System.err.println("Feed card refused: " + refused.code);
        } catch (Exception unavailable) {
            entry.put("pending", "publish");
            System.err.println("Feed card not published yet: " + unavailable.getMessage());
        }
    }

    /** Takes a card down from the Feed and forgets it; one the Feed could not be reached for is retried. */
    private void withdraw(String cardId) throws Exception {
        JSONObject cards = state.getJSONObject("cards");
        JSONObject entry = cards.optJSONObject(cardId);
        if (entry == null) return;
        if (withdrawFromFeed(entry)) {
            cards.remove(cardId);
            unlink(cardId);
        } else entry.put("pending", "retract");
    }

    private boolean withdrawFromFeed(JSONObject entry) {
        if (!entry.optBoolean("shown")) return true;
        try {
            feed.call("feed/retract", new JSONObject().put("id", entry.getString("cardId")));
            return true;
        } catch (Refused gone) {
            // Already gone (removed, reset): nothing is left to take down.
            return true;
        } catch (Exception unavailable) {
            System.err.println("Feed card not withdrawn yet: " + unavailable.getMessage());
            return false;
        }
    }

    private void unlink(String cardId) throws Exception {
        JSONObject items = state.getJSONObject("items");
        for (String key : keys(items)) {
            JSONObject item = items.getJSONObject(key);
            if (item.optString("cardId").equals(cardId)) item.remove("cardId");
        }
    }

    /**
     * Housekeeping, every few minutes: shows cards whose time came, withdraws expired ones, retries
     * what could not reach the Feed, reads back what the user did, and forgets old items. A null
     * account changes nothing. Returns the items whose {@code nextCheckAt} came, which are cleared.
     */
    synchronized JSONArray tend(String account) {
        JSONArray due = new JSONArray();
        if (account == null) return due;
        try {
            long now = clock.now();
            JSONObject root = load(account), cards = root.getJSONObject("cards"), items = root.getJSONObject("items");
            readActions(root, now);
            for (String id : keys(cards)) {
                JSONObject entry = cards.optJSONObject(id);
                if (entry == null) continue;
                String pending = entry.optString("pending");
                if (pending.equals("retract") || entry.optLong("expiresAt") <= now) withdraw(id);
                else if (pending.equals("hide")) { if (withdrawFromFeed(entry)) entry.put("shown", false).put("pending", ""); }
                else if (pending.equals("publish") || !entry.optBoolean("shown") && entry.optLong("showFrom") <= now && !pending.equals("refused")) show(entry);
            }
            for (String key : keys(items)) {
                JSONObject item = items.getJSONObject(key);
                long check = item.optLong("nextCheckAt");
                if (check > 0 && check <= now) {
                    item.put("nextCheckAt", 0);
                    due.put(view(item, now));
                }
            }
            prune(items, now, false);
            save();
        } catch (Exception failure) {
            System.err.println("Feed cards not tended: " + failure.getMessage());
        }
        return due;
    }

    /** Withdraws every card of {@code app} and forgets its items (its reminders were switched off, or it was disconnected). */
    synchronized void forget(String account, String app) {
        try {
            JSONObject root = load(account), cards = root.getJSONObject("cards"), items = root.getJSONObject("items");
            for (String id : keys(cards)) if (cards.getJSONObject(id).optString("app").equals(app)) withdraw(id);
            for (String key : keys(items)) if (items.getJSONObject(key).optString("app").equals(app) && items.getJSONObject(key).optString("cardId").isEmpty()) items.remove(key);
            save();
        } catch (Exception failure) {
            System.err.println("Feed cards not withdrawn: " + failure.getMessage());
        }
    }

    /** Counts for the status read: tracked items, shown and waiting cards, and today's user actions by kind. */
    synchronized JSONObject status(String account) throws Exception {
        long now = clock.now();
        JSONObject root = load(account);
        int shown = 0, waiting = 0;
        JSONObject cards = root.getJSONObject("cards");
        for (String id : keys(cards)) {
            JSONObject card = cards.getJSONObject(id);
            if (card.optBoolean("shown")) shown++;
            else if (card.optLong("showFrom") > now) waiting++;
        }
        JSONObject today = new JSONObject();
        JSONArray actions = root.getJSONArray("actions");
        for (int index = 0; index < actions.length(); index++) {
            JSONObject action = actions.getJSONObject(index);
            if (day(action.optLong("at")).equals(day(now))) today.put(action.getString("action"), today.optInt(action.getString("action")) + 1);
        }
        return new JSONObject().put("items", root.getJSONObject("items").length()).put("cardsShown", shown).put("cardsWaiting", waiting).put("actionsToday", today);
    }

    /**
     * Reads the Home Feed's event stream for connector cards since the last cursor: a removal and an
     * action ({@code dismiss} is "done") are recorded, and a removed or done card's state is kept so
     * the same card does not come back. The first read starts at the stream's current head.
     */
    private void readActions(JSONObject root, long now) {
        String text;
        try {
            String after = root.optString("cursor");
            text = feed.events("after=" + java.net.URLEncoder.encode(after.isEmpty() ? "now" : after, StandardCharsets.UTF_8) + "&cardIdPrefix=" + PREFIX);
        } catch (Exception unavailable) {
            return;
        }
        JSONObject cards = root.optJSONObject("cards"), items = root.optJSONObject("items");
        if (cards == null || items == null) return;
        String cursor = root.optString("cursor");
        for (String line : text.split("\n")) {
            if (line.isBlank()) continue;
            JSONObject frame;
            try { frame = new JSONObject(line.trim()); } catch (Exception partial) { continue; }
            String type = frame.optString("type");
            if (type.equals("ready") && cursor.isEmpty()) cursor = frame.optString("through", cursor);
            if (type.equals("checkpoint")) cursor = frame.optString("through", cursor);
            if (!type.equals("event")) continue;
            cursor = frame.optString("cursor", cursor);
            String cardId = frame.optString("cardId"), op = frame.optString("op");
            JSONObject entry = cards.optJSONObject(cardId);
            if (entry == null || frame.optString("origin").equals("agent")) continue;
            String action = switch (op) {
                case "remove" -> "removed";
                case "action" -> switch (frame.optString("intentType")) {
                    case "dismiss" -> "done";
                    case "ask-taku" -> "asked";
                    case "open-url", "open-app" -> "opened";
                    default -> frame.optString("actionId").equals("ask-taku") ? "asked" : "acted";
                };
                case "pin" -> "pinned";
                default -> "";
            };
            if (action.isEmpty() || !frame.optString("phase", "accepted").equals("accepted")) continue;
            try {
                record(frame.optLong("at", now), cardId, entry.optString("item"), entry.optString("kind"), entry.optString("app"), action);
                if (action.equals("removed") || action.equals("done")) {
                    JSONObject item = items.optJSONObject(entry.optString("item"));
                    if (item != null) {
                        JSONArray removed = item.optJSONArray("removedStates") == null ? new JSONArray() : item.getJSONArray("removedStates");
                        if (!contains(removed, entry.optString("state"))) removed.put(entry.optString("state"));
                        while (removed.length() > 20) removed.remove(0);
                        item.put("removedStates", removed);
                        if (action.equals("done")) item.put("disposition", "ignore");
                        item.remove("cardId");
                    }
                    cards.remove(cardId);
                }
            } catch (Exception malformed) {
                // One frame that cannot be kept does not stop the rest.
            }
        }
        try { root.put("cursor", cursor); } catch (Exception impossible) { /* a string always fits */ }
    }

    private void record(long at, String cardId, String item, String kind, String app, String action) throws Exception {
        JSONArray actions = state.getJSONArray("actions");
        actions.put(new JSONObject().put("at", at).put("cardId", cardId).put("item", item).put("kind", kind).put("app", app).put("action", action));
        while (actions.length() > MAX_ACTIONS_KEPT) actions.remove(0);
    }

    private void prune(JSONObject items, long now, boolean hard) throws Exception {
        for (String key : keys(items)) {
            JSONObject item = items.getJSONObject(key);
            boolean idle = item.optString("cardId").isEmpty() && item.optLong("nextCheckAt") == 0;
            if (idle && (hard || now - item.optLong("updatedAt") > ITEM_RETENTION)) items.remove(key);
        }
    }

    // ---------------------------------------------------------------- values

    /** {@code <app id>:<the app's own ID>}. */
    static String itemKey(String value) {
        String key = value == null ? "" : value.trim();
        if (!key.matches("[a-z][a-z0-9-]{1,39}:[^\\p{Cntrl}]{1,200}")) throw new Rejected("INVALID_ITEM", "item is \"<app id>:<the app's own ID>\", e.g. gmail:18f0a1b2c3d4e5f6");
        return key;
    }

    /** Epoch ms from a number or an ISO 8601 time (an offset time, an instant, a local time or a date in the device's zone). */
    long time(Object value, String field) {
        if (value instanceof Number number) return number.longValue() < 100_000_000_000L ? number.longValue() * 1000 : number.longValue();
        String text = value == null ? "" : value.toString().trim();
        try { return OffsetDateTime.parse(text).toInstant().toEpochMilli(); } catch (Exception notOffset) { /* next form */ }
        try { return Instant.parse(text).toEpochMilli(); } catch (Exception notInstant) { /* next form */ }
        try { return LocalDateTime.parse(text).atZone(zone.get()).toInstant().toEpochMilli(); } catch (Exception notLocal) { /* next form */ }
        try { return LocalDate.parse(text).atStartOfDay(zone.get()).toInstant().toEpochMilli(); } catch (Exception notDate) { /* refused below */ }
        throw new Rejected("INVALID_TIME", field + " is an ISO 8601 time or epoch milliseconds");
    }

    private String day(long at) {
        return Instant.ofEpochMilli(at).atZone(zone.get()).toLocalDate().toString();
    }

    private static String appName(String app) {
        Connectors.App known = Connectors.find(app);
        return known != null ? known.name : "Taku";
    }

    private static String without(Set<String> values, String left) {
        List<String> out = new ArrayList<>(values);
        out.remove(left);
        return out.toString();
    }

    private static boolean contains(JSONArray values, String value) {
        for (int index = 0; values != null && index < values.length(); index++) if (values.optString(index).equals(value)) return true;
        return false;
    }

    static String digest(String value) throws Exception {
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

    // ---------------------------------------------------------------- what is kept

    private JSONObject load(String account) throws Exception {
        if (state == null) {
            try {
                File file = new File(directory, "feed.json");
                if (file.isFile()) state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            } catch (Exception unreadable) {
                // Starts empty: cards left behind expire in the Feed by themselves.
            }
            if (state == null) state = new JSONObject();
            for (String field : new String[] {"items", "cards"}) if (state.optJSONObject(field) == null) state.put(field, new JSONObject());
            if (state.optJSONArray("actions") == null) state.put("actions", new JSONArray());
            if (!state.has("account")) state.put("account", account == null ? "" : account);
        }
        if (account != null && !account.equals(state.optString("account"))) {
            JSONObject cards = state.getJSONObject("cards");
            for (String id : keys(cards)) withdraw(id);
            // What could not be withdrawn stays listed for withdrawal only; nothing else is carried over.
            state = new JSONObject().put("account", account).put("items", new JSONObject()).put("cards", cards).put("actions", new JSONArray());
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
