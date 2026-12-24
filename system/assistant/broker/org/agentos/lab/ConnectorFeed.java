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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The tracked items and Home Feed cards of automatic reminders. The Feed agent ({@link FeedAgent})
 * decides what deserves a card, designs it and chooses when it shows ({@code showAt}) and when it goes
 * ({@code expiresAt}); this class holds those times to their limits ({@link #window}) and keeps the
 * card's lifecycle: published, replaced, scheduled for later, expired, withdrawn, removed by the user.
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
    /** The Home Feed: {@code feed/publish}, {@code feed/retract}, and {@code feed/connector-actions}. */
    interface Feed {
        JSONObject call(String method, JSONObject argument) throws Exception;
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

    /**
     * What a write of the Feed agent must still be bound to: called with the item's app (null for a
     * retraction, which checks the account only) under this class's lock, before anything changes,
     * and throws {@link Rejected} when the turn's account or that app's reminders changed since the
     * turn was woken ({@link FeedAgent}).
     */
    interface Guard {
        void check(String app);
    }

    static final long MINUTE = 60_000L, HOUR = 60 * MINUTE, DAY = 24 * HOUR;
    /** A card shows at most this far ahead, and no card stays longer than this. */
    static final long MAX_LIFE = 48 * HOUR;

    static final Set<String> DISPOSITIONS = Set.of("card", "digest", "track", "ignore");
    /** Components of the Home Feed's {@code taku-feed-1} catalog (system/agent-app/src/feed/feedCatalog.ts). */
    static final Set<String> COMPONENTS = Set.of("Column", "Row", "Spacer", "Text", "Value", "Icon", "AppHeader", "CornerTag", "Inset",
            "MessageQuote", "Button", "IconButton", "Tags", "Segmented", "ProductImage", "Image", "Avatar", "Checklist", "ProgressBar",
            "ArcGauge", "MapRoute", "OptionRow", "MediaStack", "SlideToAct", "Pager", "Cover", "Chip", "Switch", "LevelTrack", "Timeline",
            "FlightRoute", "Link", "Dots");
    static final Set<String> INTENTS = Set.of("ask-taku", "open-app", "open-url", "reply-email", "dismiss", "none");
    static final String PREFIX = "rec.connector.", ICON = "asset:feed/icons/sparkle-8.svg";
    static final int MAX_ELEMENTS = 96, MAX_CARD_CHARS = 100_000, MAX_ACTIONS_KEPT = 500, MAX_ITEMS = 1000, MAX_REPLIES_KEPT = 200;
    /** A tracked item's check that the event bus did not take is offered again after this, doubling up to {@link #MAX_CHECK_RETRY}. */
    static final long CHECK_RETRY = MINUTE, MAX_CHECK_RETRY = HOUR;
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
    synchronized JSONObject track(String account, JSONObject args, Guard guard) throws Exception {
        long now = clock.now();
        JSONObject items = load(account).getJSONObject("items");
        guard.check(appOf(itemKey(args.optString("item"))));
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
            // Items with a card or a check to come are never pruned: a full store refuses new items, and still updates its own.
            if (items.length() >= MAX_ITEMS)
                throw new Rejected("TOO_MANY_ITEMS", "at most " + MAX_ITEMS + " items are tracked, all with a card or a check to come; retract cards or track items with disposition ignore first");
            item = new JSONObject().put("item", key).put("app", key.substring(0, key.indexOf(':'))).put("createdAt", now).put("revision", 0)
                    .put("removedStates", new JSONArray());
            items.put(key, item);
        }
        item.put("disposition", disposition).put("updatedAt", now).put("revision", item.optLong("revision") + 1).put("judgedDay", day(now));
        for (String field : new String[] {"title", "summary"}) if (args.has(field)) item.put(field, cut(args.optString(field), field.equals("title") ? 160 : 400));
        if (args.has("state")) item.put("state", cut(args.optString("state"), 200));
        item.put("judgedState", item.optString("state"));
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
        for (String field : new String[] {"item", "app", "title", "summary", "state", "disposition", "cardId"})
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
     * Publishes (or schedules) the card of one item. The agent gives {@code item}, {@code score}
     * (0 to 1), {@code title}, {@code summary}, the card's {@code spec}, {@code uiState} and
     * {@code actions} in {@code taku-feed-1} form, an optional {@code pin}, the item's {@code state},
     * and when the card shows ({@code showAt}, now when left out) and goes ({@code expiresAt}),
     * which {@link #window} checks. The item's own times ({@code startsAt}, {@code endsAt},
     * {@code dueAt}) are kept with it, and do not move the card.
     */
    synchronized JSONObject publish(String account, JSONObject args, Guard guard) throws Exception {
        long now = clock.now();
        JSONObject items = load(account).getJSONObject("items");
        String key = itemKey(args.optString("item"));
        guard.check(appOf(key));
        JSONObject existing = items.optJSONObject(key);
        String stateValue = cut(args.optString("state", existing == null ? "" : existing.optString("state")), 200);
        if (existing != null && contains(existing.optJSONArray("removedStates"), stateValue))
            throw new Rejected("REMOVED_BY_USER", "the user removed this item's card in this state; publish again only when the item changes");
        long[] window = window(args, now);
        String app = appOf(key);
        JSONObject declared = args.optJSONObject("actions");
        for (Iterator<String> ids = declared == null ? java.util.Collections.emptyIterator() : declared.keys(); ids.hasNext(); ) {
            String id = ids.next();
            JSONObject intent = declared.optJSONObject(id) == null ? null : declared.getJSONObject(id).optJSONObject("intent");
            if (intent != null && intent.optString("type").equals("reply-email") && !intent.optString("app").equals(app))
                throw new Rejected("INVALID_CARD", "actions." + id + ": a reply-email card replies in its own item's app (" + app + ")");
        }
        String cardId = PREFIX + app + "." + digest(key);
        JSONObject card = envelope(cardId, appName(app), "bolt", args, window, now);
        JSONObject trackArgs = new JSONObject(args.toString()).put("disposition", "card").put("state", stateValue);
        for (String field : new String[] {"spec", "uiState", "actions", "pin", "score", "showAt", "expiresAt"}) trackArgs.remove(field);
        JSONObject item = upsert(items, trackArgs, now);
        item.put("cardId", cardId);
        return place(key, app, cardId, stateValue, card, window, now, null);
    }

    /**
     * The daily digest: one card for several items ({@code items}, keys of tracked items), with the
     * agent's {@code title}, {@code summary}, {@code spec}, {@code uiState} and {@code actions}. One
     * digest a day; publishing it again the same day replaces it. Its times are fixed: it shows now
     * and expires at the next 08:00 ({@link #digestWindow}).
     */
    synchronized JSONObject digestCard(String account, JSONObject args, Guard guard) throws Exception {
        long now = clock.now();
        JSONObject items = load(account).getJSONObject("items");
        JSONArray covered = args.optJSONArray("items");
        if (covered == null || covered.length() == 0 || covered.length() > 50) throw new Rejected("INVALID_ITEMS", "items lists 1 to 50 tracked item keys");
        if (args.has("showAt") || args.has("expiresAt"))
            throw new Rejected("FIXED_TIMES", "the digest shows now and expires at the next 08:00; leave out showAt and expiresAt");
        List<String> keys = new ArrayList<>();
        java.util.TreeSet<String> sources = new java.util.TreeSet<>();
        for (int index = 0; index < covered.length(); index++) {
            String key = itemKey(covered.optString(index));
            if (!items.has(key)) throw new Rejected("UNKNOWN_ITEM", key + " is not tracked; track it first");
            guard.check(appOf(key));
            keys.add(key);
            sources.add(appOf(key));
        }
        JSONObject declared = args.optJSONObject("actions");
        if (declared != null && declared.toString().contains("\"reply-email\""))
            throw new Rejected("INVALID_CARD", "the digest offers no reply; reply-email belongs on an item's own card");
        long[] window = digestWindow(now);
        String cardId = PREFIX + "digest." + day(now).replace("-", "");
        JSONObject card = envelope(cardId, "Taku", "list", args, window, now);
        for (String key : keys) items.getJSONObject(key).put("disposition", "digest").put("digestCard", cardId).put("updatedAt", now).put("judgedDay", day(now));
        // The digest's member items and their apps, so switching an app off or disconnecting it takes the digest down too.
        JSONObject members = new JSONObject().put("items", new JSONArray(keys)).put("sources", new JSONArray(sources));
        return place("digest:" + day(now), "digest", cardId, day(now), card, window, now, members).put("items", keys.size());
    }

    /** Takes an item's card down ({@code item}), or one card by its ID ({@code cardId}). {@code ignore:true} also stops tracking the item. */
    synchronized JSONObject retract(String account, JSONObject args, Guard guard) throws Exception {
        JSONObject root = load(account);
        guard.check(null);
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
                    .put("line", pin == null ? "" : pin.optString("detail"))
                    .put("score", card.optDouble("score")).put("rank", card.optDouble("rank")).put("createdAt", card.optLong("createdAt"))
                    .put("showFrom", card.optLong("showFrom")).put("expiresAt", card.optLong("expiresAt"))
                    .put("shown", card.optBoolean("shown")).put("waiting", !card.optBoolean("shown") && card.optLong("showFrom") > now)
                    .put("refused", card.optString("refused")));
        }
        rows.sort((a, b) -> Double.compare(b.optDouble("rank"), a.optDouble("rank")));
        return new JSONArray(rows);
    }

    /**
     * The reply that action {@code actionId} of {@code cardId} offers, as the card was published: its
     * {@code reply-email} intent ({@code app}, {@code threadId}, {@code to}, {@code subject}, {@code text})
     * and the card's publication {@code revision}, when the card is still live and belongs to
     * {@code app}, with the send {@code attempt} recorded for the card ({@link #replyAttempt}), if any.
     * A card that is gone but has a recorded attempt answers {@code available:false} with it, so a
     * sheet whose send was cut off learns what happened; {@code NO_REPLY} otherwise.
     */
    synchronized JSONObject replyTarget(String account, String cardId, String app, String actionId) throws Exception {
        long now = clock.now();
        JSONObject root = load(account), entry = root.getJSONObject("cards").optJSONObject(cardId);
        JSONObject attempt = replies(root).optJSONObject(cardId);
        if (entry == null || entry.optString("pending").equals("retract") || entry.optLong("expiresAt") <= now || !entry.optString("app").equals(app)) {
            if (attempt != null && attempt.optString("app").equals(app))
                return new JSONObject().put("cardId", cardId).put("available", false).put("attempt", attemptView(attempt));
            throw new Rejected("NO_REPLY", "this card is gone or is not one of " + app + "'s");
        }
        JSONObject actions = entry.getJSONObject("card").optJSONObject("actions");
        JSONObject action = actions == null ? null : actions.optJSONObject(actionId);
        JSONObject intent = action == null ? null : action.optJSONObject("intent");
        if (intent == null || !intent.optString("type").equals("reply-email") || !intent.optString("app").equals(app))
            throw new Rejected("NO_REPLY", "this card offers no reply as " + actionId);
        JSONObject target = new JSONObject(intent.toString()).put("cardId", cardId).put("actionId", actionId).put("revision", entry.optLong("revision")).put("available", true);
        // A reply sent from an earlier publication of the card does not stand in the way of this one's.
        if (attempt != null && (!attempt.optString("state").equals("sent") || attempt.optLong("revision") == entry.optLong("revision")))
            target.put("attempt", attemptView(attempt));
        return target;
    }

    /**
     * Records one send of the reply of {@code cardId} at publication {@code revision}, durably and
     * before anything is sent: {@code begin} (refused with {@code REPLY_OUTCOME_UNKNOWN} while an
     * earlier send of the card, of any revision, has no known outcome, and {@code REPLY_ALREADY_SENT}
     * after this revision's was sent), then {@code sent}, {@code unknown} (sent, but no clear answer came back) or
     * {@code failed} (nothing was sent; the record goes, so the user may send again). An
     * {@code unknown} send stays until the user says what happened ({@link #resolveReply}).
     */
    synchronized void replyAttempt(String account, String cardId, String app, long revision, String step) throws Exception {
        long now = clock.now();
        JSONObject root = load(account), replies = replies(root), attempt = replies.optJSONObject(cardId);
        switch (step) {
            case "begin" -> {
                boolean sent = attempt != null && attempt.optString("state").equals("sent");
                if (sent && attempt.optLong("revision") == revision) throw new Rejected("REPLY_ALREADY_SENT", "this card's reply was already sent");
                // A send in doubt holds back every later revision of the card too: it may have answered the same thread.
                if (attempt != null && !sent) throw new Rejected("REPLY_OUTCOME_UNKNOWN", "an earlier send of this reply has no known outcome; check the app's sent mail first");
                replies.put(cardId, new JSONObject().put("app", app).put("revision", revision).put("state", "sending").put("at", now));
            }
            case "sent", "unknown" -> {
                if (attempt == null || attempt.optLong("revision") != revision) return;
                attempt.put("state", step).put("at", now);
            }
            case "failed" -> {
                if (attempt == null || attempt.optLong("revision") != revision) return;
                replies.remove(cardId);
            }
            default -> throw new IllegalArgumentException(step);
        }
        trimReplies(replies, now);
        save();
    }

    /**
     * The user says what became of a send whose outcome is unknown: {@code sent} (it is in their sent
     * mail; the card goes as after a reply) or not (the record goes, and the reply may be sent again).
     * Nothing to resolve is not an error.
     */
    synchronized JSONObject resolveReply(String account, String cardId, long revision, boolean sent) throws Exception {
        JSONObject root = load(account), replies = replies(root), attempt = replies.optJSONObject(cardId);
        if (attempt == null || attempt.optLong("revision") != revision || attempt.optString("state").equals("sent"))
            return new JSONObject().put("cardId", cardId).put("resolved", false);
        if (sent) {
            attempt.put("state", "sent").put("at", clock.now());
            replied(account, cardId, revision);
        } else replies.remove(cardId);
        save();
        return new JSONObject().put("cardId", cardId).put("resolved", true).put("sent", sent);
    }

    /**
     * The user replied from {@code cardId} at publication {@code revision}: recorded ({@code replied}),
     * and that revision of the card goes as when they mark it done. A newer revision published
     * meanwhile stays. Returns false when the card could not be taken down from the Feed yet (it is
     * retried at the next tend).
     */
    synchronized boolean replied(String account, String cardId, long revision) throws Exception {
        long now = clock.now();
        JSONObject root = load(account), entry = root.getJSONObject("cards").optJSONObject(cardId);
        if (entry == null) return true;
        record(now, cardId, entry.optString("item"), entry.optString("app"), "replied");
        if (entry.optLong("revision") != revision) {
            save();
            return true;
        }
        JSONObject item = root.getJSONObject("items").optJSONObject(entry.optString("item"));
        if (item != null) {
            JSONArray removed = item.optJSONArray("removedStates") == null ? new JSONArray() : item.getJSONArray("removedStates");
            if (!contains(removed, entry.optString("state"))) removed.put(entry.optString("state"));
            while (removed.length() > 20) removed.remove(0);
            item.put("removedStates", removed).put("disposition", "ignore");
        }
        boolean gone = withdraw(cardId);
        save();
        return gone;
    }

    private static JSONObject replies(JSONObject root) throws Exception {
        if (root.optJSONObject("replies") == null) root.put("replies", new JSONObject());
        return root.getJSONObject("replies");
    }

    private static JSONObject attemptView(JSONObject attempt) throws Exception {
        return new JSONObject().put("revision", attempt.optLong("revision")).put("state", attempt.optString("state")).put("at", attempt.optLong("at"));
    }

    /** Sends a week old are forgotten, then the oldest past {@link #MAX_REPLIES_KEPT}; one with no known outcome stays a week. */
    private static void trimReplies(JSONObject replies, long now) throws Exception {
        List<String> ids = keys(replies);
        ids.sort((a, b) -> Long.compare(replies.optJSONObject(a).optLong("at"), replies.optJSONObject(b).optLong("at")));
        int left = ids.size();
        for (String id : ids) {
            JSONObject attempt = replies.optJSONObject(id);
            if (attempt == null || now - attempt.optLong("at") > ITEM_RETENTION || left > MAX_REPLIES_KEPT) { replies.remove(id); left--; }
        }
    }

    /** What happened to the cards, newest first: {@code published}, {@code opened}, {@code asked}, {@code done}, {@code replied}, {@code removed}, {@code pinned}. */
    synchronized JSONArray actions(String account, int limit) throws Exception {
        JSONArray actions = load(account).getJSONArray("actions");
        JSONArray out = new JSONArray();
        for (int index = actions.length() - 1; index >= 0 && out.length() < limit; index--) out.put(actions.get(index));
        return out;
    }

    private JSONObject place(String key, String app, String cardId, String stateValue, JSONObject card, long[] window, long now, JSONObject members) throws Exception {
        JSONObject cards = state.getJSONObject("cards");
        JSONObject before = cards.optJSONObject(cardId);
        // Every publication has its own revision, never reused (not even after the card went), so the
        // Home Feed's action frames and a reply sheet name the very card the user saw.
        long revision = state.optLong("revision") + 1;
        state.put("revision", revision);
        card.put("revision", revision);
        JSONObject entry = new JSONObject().put("cardId", cardId).put("item", key).put("app", app).put("state", stateValue).put("revision", revision)
                .put("score", card.getDouble("score")).put("rank", card.getDouble("rank")).put("createdAt", now)
                .put("showFrom", window[0]).put("expiresAt", window[1]).put("card", card)
                .put("shown", before != null && before.optBoolean("shown")).put("pending", "");
        if (members != null) entry.put("members", members);
        cards.put(cardId, entry);
        if (window[0] <= now) show(entry);
        else if (entry.optBoolean("shown")) {
            // A card already on the Feed whose new state belongs later comes down until then.
            if (withdrawFromFeed(entry)) entry.put("shown", false);
            else entry.put("pending", "hide");
        }
        if (before == null) record(now, cardId, key, app, "published");
        save();
        JSONObject answer = new JSONObject().put("cardId", cardId).put("showFrom", Instant.ofEpochMilli(window[0]).toString())
                .put("expiresAt", Instant.ofEpochMilli(window[1]).toString()).put("shown", entry.optBoolean("shown"))
                .put("waiting", window[0] > now).put("replaced", before != null).put("rank", entry.getDouble("rank")).put("revision", revision);
        if (!entry.optString("refused").isEmpty()) answer.put("refusedByFeed", entry.getString("refused"));
        return answer;
    }

    // ---------------------------------------------------------------- time windows

    /**
     * When an item's card shows and when it expires, as the agent chose them: {@code showAt} (an
     * ISO 8601 time or epoch milliseconds; now when left out or past) and {@code expiresAt}
     * (required). A card shows at most {@link #MAX_LIFE} ahead and stays at most {@link #MAX_LIFE};
     * a time outside those limits is refused, not moved, so the agent always knows the card's real
     * times and chooses new ones (or tracks the item with {@code nextCheckAt}).
     */
    long[] window(JSONObject args, long now) {
        if (!args.has("expiresAt") || args.isNull("expiresAt"))
            throw new Rejected("MISSING_TIME", "expiresAt is when the card goes (ISO 8601 time or epoch milliseconds); showAt is when it shows, now when left out");
        long expires = time(args.opt("expiresAt"), "expiresAt");
        long show = args.has("showAt") && !args.isNull("showAt") ? Math.max(time(args.opt("showAt"), "showAt"), now) : now;
        if (expires <= now) throw new Rejected("ALREADY_OVER", "expiresAt has passed; choose a later one, or track or ignore the item");
        if (expires <= show) throw new Rejected("INVALID_WINDOW", "expiresAt is after showAt");
        if (show - now > MAX_LIFE) throw new Rejected("TOO_EARLY", "showAt is more than 48 hours from now; track the item with nextCheckAt and publish it closer to the time");
        if (expires - show > MAX_LIFE) throw new Rejected("TOO_LONG", "a card stays at most 48 hours; choose an expiresAt within 48 hours of showAt");
        return new long[] {show, expires};
    }

    /** The digest's fixed times: now until the first 08:00 at least an hour away. */
    long[] digestWindow(long now) {
        return new long[] {now, nextMorning(now + HOUR)};
    }

    /** The first 08:00 local time at or after {@code at}. */
    long nextMorning(long at) {
        ZonedDateTime time = Instant.ofEpochMilli(at).atZone(zone.get());
        ZonedDateTime morning = time.toLocalDate().atTime(8, 0).atZone(zone.get());
        if (morning.toInstant().toEpochMilli() < at) morning = morning.plusDays(1);
        return morning.toInstant().toEpochMilli();
    }

    // ---------------------------------------------------------------- the card itself

    /**
     * The Home Feed card ({@code taku.feed-card/1}) from the agent's parts, after checking them. Its
     * rank comes from the agent's score; {@code glyph} is the pin's icon when the agent gives no pin.
     */
    private JSONObject envelope(String cardId, String appName, String glyph, JSONObject args, long[] window, long now) throws Exception {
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
        headerLogos(spec);
        JSONObject pin = args.optJSONObject("pin");
        if (pin == null) pin = new JSONObject().put("label", cut(appName, 24)).put("detail", cut(title, 32))
                .put("icon", new JSONObject().put("kind", "pixel").put("glyph", glyph));
        else pin = checkedPin(pin);
        double rank = 1.0 + 0.4 * score + now * 1e-14;
        JSONObject card = new JSONObject().put("schema", "taku.feed-card/1").put("id", cardId)
                .put("source", new JSONObject().put("id", "agent").put("app", cut(appName, 40)).put("icon", ICON))
                .put("layout", new JSONObject().put("span", "full").put("surface", "card"))
                .put("rank", rank).put("score", score).put("createdAt", now).put("showAt", window[0]).put("expiresAt", window[1]).put("pinned", false)
                .put("summary", summary).put("pin", pin)
                .put("ui", new JSONObject().put("catalog", "taku-feed-1").put("state", uiState).put("spec", spec))
                .put("actions", actions);
        if (card.toString().length() > MAX_CARD_CHARS) throw new Rejected("CARD_TOO_LARGE", "the card is larger than " + MAX_CARD_CHARS + " characters");
        return card;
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
            if (type.equals("reply-email")) replyIssues("actions." + id, intent, issues);
        }
        if (uiState == null) issues.add("uiState is an object");
        return issues;
    }

    /**
     * A {@code reply-email} intent: the user's reply to one email thread, sent only after they review
     * and edit it on the Taku app's reply sheet and tap Send. {@code app} (a connector whose cards may
     * offer a reply, {@link Connectors#REPLY_TOOLS}), {@code threadId} (the app's own ID of the thread),
     * {@code to} (the address the reply goes to), {@code subject}, and {@code text}, the suggested reply.
     */
    private static void replyIssues(String name, JSONObject intent, List<String> issues) {
        for (Iterator<String> keys = intent.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!Set.of("type", "app", "threadId", "to", "subject", "text").contains(key)) issues.add(name + ": reply-email has no field " + key);
        }
        if (!Connectors.REPLY_TOOLS.containsKey(intent.optString("app"))) issues.add(name + ": reply-email app is one of " + Connectors.REPLY_TOOLS.keySet());
        if (!intent.optString("threadId").matches("[A-Za-z0-9_-]{1,128}")) issues.add(name + ": reply-email threadId is the app's thread ID");
        if (!Connectors.email(intent.optString("to"))) issues.add(name + ": reply-email to is the email address the reply goes to");
        String subject = intent.optString("subject"), text = intent.optString("text");
        if (subject.isBlank() || subject.length() > 200) issues.add(name + ": reply-email subject is 1 to 200 characters");
        if (text.isBlank() || text.length() > Connectors.MAX_REPLY_CHARS) issues.add(name + ": reply-email text is the suggested reply, 1 to " + Connectors.MAX_REPLY_CHARS + " characters");
    }

    /** The apps whose own logo the Home Feed carries ({@code asset:feed/<app>/logo.svg}); other headers show their title alone. */
    static final Set<String> HEADER_LOGOS = Set.of("asset:feed/slack/logo.svg", "asset:feed/instagram/logo.svg");

    /**
     * An AppHeader's icon stays only when it is one of {@link #HEADER_LOGOS}: a generic glyph there
     * (the 8 dp sparkle) drew as empty space before the app's name on Gmail and Calendar cards.
     */
    private static void headerLogos(JSONObject spec) {
        JSONObject elements = spec.optJSONObject("elements");
        if (elements == null) return;
        for (Iterator<String> ids = elements.keys(); ids.hasNext(); ) {
            JSONObject element = elements.optJSONObject(ids.next());
            JSONObject props = element == null || !element.optString("type").equals("AppHeader") ? null : element.optJSONObject("props");
            if (props != null && props.has("icon") && !HEADER_LOGOS.contains(props.optString("icon"))) props.remove("icon");
        }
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
            for (String field : new String[] {"score", "showAt"}) card.remove(field);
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

    /** Takes a card down from the Feed and forgets it; one the Feed could not be reached for is retried (false). */
    private boolean withdraw(String cardId) throws Exception {
        JSONObject cards = state.getJSONObject("cards");
        JSONObject entry = cards.optJSONObject(cardId);
        if (entry == null) return true;
        if (withdrawFromFeed(entry)) {
            cards.remove(cardId);
            unlink(cardId);
            return true;
        }
        entry.put("pending", "retract");
        return false;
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
     * account changes nothing.
     *
     * <p>Returns the checks to put on the event bus now: an item whose {@code nextCheckAt} came gets
     * a pending check with a stable {@code checkId}, kept until the bus takes it ({@link #checkAccepted});
     * one the bus did not take is offered again later ({@link #checkFailed}). Each returned row is the
     * item's view with {@code checkId}.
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
                    // A newer check takes the place of one the bus has not taken yet.
                    item.put("pendingCheck", new JSONObject().put("id", "check:" + digest(key + "\n" + check)).put("revision", item.optLong("revision"))
                            .put("retryAt", now).put("attempts", 0)).put("nextCheckAt", 0);
                }
                JSONObject pending = item.optJSONObject("pendingCheck");
                if (pending != null && pending.optLong("retryAt") <= now) due.put(view(item, now).put("checkId", pending.getString("id")));
            }
            prune(items, now, false);
            trimReplies(replies(root), now);
            save();
        } catch (Exception failure) {
            System.err.println("Feed cards not tended: " + failure.getMessage());
        }
        return due;
    }

    /** The event bus took check {@code checkId} of {@code item}: it is no longer pending (a newer check of the item stays). */
    synchronized void checkAccepted(String account, String item, String checkId) {
        try {
            JSONObject entry = load(account).getJSONObject("items").optJSONObject(item);
            JSONObject pending = entry == null ? null : entry.optJSONObject("pendingCheck");
            if (pending == null || !pending.optString("id").equals(checkId)) return;
            entry.remove("pendingCheck");
            save();
        } catch (Exception failure) {
            System.err.println("Tracked item check not cleared: " + failure.getMessage());
        }
    }

    /**
     * The event bus did not take check {@code checkId}: offered again after {@link #CHECK_RETRY},
     * doubling up to {@link #MAX_CHECK_RETRY}; {@code permanent} (the event itself is malformed) drops it.
     */
    synchronized void checkFailed(String account, String item, String checkId, boolean permanent) {
        try {
            JSONObject entry = load(account).getJSONObject("items").optJSONObject(item);
            JSONObject pending = entry == null ? null : entry.optJSONObject("pendingCheck");
            if (pending == null || !pending.optString("id").equals(checkId)) return;
            int attempts = pending.optInt("attempts") + 1;
            if (permanent) entry.remove("pendingCheck");
            else pending.put("attempts", attempts).put("retryAt", clock.now() + Math.min(MAX_CHECK_RETRY, CHECK_RETRY << Math.min(attempts - 1, 6)));
            save();
        } catch (Exception failure) {
            System.err.println("Tracked item check not kept: " + failure.getMessage());
        }
    }

    /**
     * Withdraws every card of {@code app} and forgets its items (its reminders were switched off, or
     * it was disconnected). A digest that covers one of its items goes too; the digest's items of
     * other apps stay tracked for the digest and come back to be judged at once, so the Feed agent can
     * make a digest of them again.
     */
    synchronized void forget(String account, String app) {
        try {
            long now = clock.now();
            JSONObject root = load(account), cards = root.getJSONObject("cards"), items = root.getJSONObject("items");
            for (String id : keys(cards)) {
                JSONObject entry = cards.getJSONObject(id);
                JSONObject members = entry.optJSONObject("members");
                if (entry.optString("app").equals(app)) withdraw(id);
                else if (members != null && contains(members.optJSONArray("sources"), app)) {
                    JSONArray covered = members.optJSONArray("items");
                    for (int index = 0; covered != null && index < covered.length(); index++) {
                        JSONObject item = items.optJSONObject(covered.optString(index));
                        if (item == null || item.optString("app").equals(app)) continue;
                        item.remove("digestCard");
                        if (item.optString("disposition").equals("digest")) item.put("nextCheckAt", now);
                    }
                    withdraw(id);
                }
            }
            for (String key : keys(items)) if (items.getJSONObject(key).optString("app").equals(app) && items.getJSONObject(key).optString("cardId").isEmpty()) items.remove(key);
            save();
        } catch (Exception failure) {
            System.err.println("Feed cards not withdrawn: " + failure.getMessage());
        }
    }

    /** Counts for the status read: tracked items, shown and waiting cards, and today's user actions by type (opened, done, ...). */
    synchronized JSONObject status(String account) throws Exception {
        long now = clock.now();
        JSONObject root = load(account);
        // Today's actions as they are now, not as the last tend (every few minutes) saw them.
        String syncError = readActions(root, now);
        save();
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
        return new JSONObject().put("items", root.getJSONObject("items").length()).put("cardsShown", shown).put("cardsWaiting", waiting).put("actionsToday", today)
                .put("actionSyncError", syncError);
    }

    /**
     * Reads the Home Feed's event stream for connector cards since the last cursor: a removal and an
     * action ({@code dismiss} is "done") are recorded, and a removed or done card's state is kept so
     * the same card does not come back. The first read starts at the stream's beginning, not its
     * head: the first card may have been published, and acted on, minutes before the first read
     * (TAKU-583: opened and asked were lost that way). Only events of cards this account still holds
     * are kept, so older history adds nothing.
     */
    private String readActions(JSONObject root, long now) {
        // Legacy pipe failures saved an empty checkpoint even when nothing was read.
        String after = root.optString("cursor");
        if (after.isBlank()) after = "0";
        // Bound work on a status read. Each complete page advances the same durable
        // cursor as the old stream, even if the next page cannot be reached.
        for (int page = 0; page < 4; page++) {
            try {
                JSONObject result = feed.call("feed/connector-actions", new JSONObject().put("after", after));
                JSONArray events = result.getJSONArray("events");
                String next = result.getString("nextCursor");
                boolean more = result.getBoolean("hasMore");
                if (next.isBlank() || (more && next.equals(after))) return "INVALID_PAGE";
                applyActions(root, events, now);
                root.put("cursor", next);
                if (!more) return null;
                after = next;
            } catch (Refused refused) {
                if (!after.equals("0") && refused.code.equals("CURSOR_EPOCH_MISMATCH")) {
                    after = "0";
                    continue;
                }
                return refused.code;
            } catch (Exception unavailable) {
                return "ACTION_SYNC_UNAVAILABLE";
            }
        }
        return "CATCHING_UP";
    }

    private void applyActions(JSONObject root, JSONArray events, long now) {
        JSONObject cards = root.optJSONObject("cards"), items = root.optJSONObject("items");
        if (cards == null || items == null) return;
        for (int index = 0; index < events.length(); index++) {
            JSONObject frame = events.optJSONObject(index);
            if (frame == null || !"gui".equals(frame.optString("origin"))) continue;
            String cardId = frame.optString("cardId"), op = frame.optString("op");
            JSONObject entry = cards.optJSONObject(cardId);
            if (entry == null) continue;
            // The user acted on the card they saw: a frame of an earlier publication (the card was
            // replaced before this read) neither records against nor removes the card shown now.
            if (!(frame.opt("revision") instanceof Number seen) || seen.longValue() != entry.optLong("revision")) continue;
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
                record(frame.optLong("at", now), cardId, entry.optString("item"), entry.optString("app"), action);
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
    }

    private void record(long at, String cardId, String item, String app, String action) throws Exception {
        JSONArray actions = state.getJSONArray("actions");
        actions.put(new JSONObject().put("at", at).put("cardId", cardId).put("item", item).put("app", app).put("action", action));
        while (actions.length() > MAX_ACTIONS_KEPT) actions.remove(0);
    }

    private void prune(JSONObject items, long now, boolean hard) throws Exception {
        for (String key : keys(items)) {
            JSONObject item = items.getJSONObject(key);
            boolean idle = item.optString("cardId").isEmpty() && item.optLong("nextCheckAt") == 0 && item.optJSONObject("pendingCheck") == null;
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

    /** The app of an item key ({@link #itemKey}). */
    static String appOf(String key) {
        return key.substring(0, key.indexOf(':'));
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
            // The revision counter carries on, so no revision is ever used twice.
            state = new JSONObject().put("account", account).put("items", new JSONObject()).put("cards", cards).put("actions", new JSONArray())
                    .put("revision", state.optLong("revision"));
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
