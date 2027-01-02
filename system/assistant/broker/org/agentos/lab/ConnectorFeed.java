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
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * Feed's event stream and kept ({@link #actions}); nothing is learned from it yet. What anyone else
 * took off the Feed is read from the Feed itself ({@link #followFeed}), which alone says what is shown.
 *
 * <p>Everything belongs to one Taku account ({@code feed.json}, owner-only). Another account signing
 * in withdraws every card first.
 */
final class ConnectorFeed {
    /** The Home Feed: {@code feed/publish}, {@code feed/retract}, {@code feed/connector-actions}, and {@code feed/list}. */
    interface Feed {
        JSONObject call(String method, JSONObject argument) throws Exception;
    }

    /** The phone's NSH projects ({@code genui/*}): compiles a card's body, or finds one compiled before. */
    interface Projects {
        /**
         * Builds {@code project} (a new source, or {@code projectId} and {@code projectRevision} of an
         * earlier one) for {@code presentationRef} without showing it anywhere, and returns its
         * {@code projectId}, {@code projectRevision}, {@code artifactKey} and {@code buildId}. {@link Refused} when it
         * does not compile or is not there. What the card says is not given to it: mail and calendar
         * text belongs to the card alone, and goes when the card goes.
         */
        JSONObject build(String presentationRef, JSONObject project) throws Exception;

        default JSONObject files(JSONObject project) throws Exception {
            throw new Refused("INVALID_CARD", "Cannot verify this calendar template. Supply project.files with a bound dismissal label.");
        }

        /**
         * What a card can be written with, as {@code genui/capabilities} tells every conversation: the NSH
         * version, the approved modules, and taku-ui with its guide and its declarations.
         */
        default JSONObject library() throws Exception {
            throw new Refused("LIBRARY_UNAVAILABLE", "the component library cannot be read here");
        }
    }

    /** The Home Feed or the project compiler answered and refused, with its code ({@code INVALID_CARD}, {@code COMPILE_FAILED}, ...). */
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
     * What a write of the Feed agent must still be bound to: called under this class's lock, first
     * with null (the account only) before that account's cards are even opened ({@link #open}), then
     * with the item's app before anything changes, and for a card once more after the Home Feed's
     * events are read ({@link #readActions(JSONObject, long, Iterable, Guard)}). Throws {@link Rejected} when the signed-in
     * account or that app's reminders are no longer what the turn was woken for ({@link FeedAgent}).
     */
    interface Guard {
        void check(String app);
    }

    static final long MINUTE = 60_000L, HOUR = 60 * MINUTE, DAY = 24 * HOUR;
    /** A card shows at most this far ahead, and no card stays longer than this. */
    static final long MAX_LIFE = 48 * HOUR;

    static final Set<String> DISPOSITIONS = Set.of("card", "digest", "track", "ignore");
    /** How wide a card is on the Feed, in the words Home reads ({@code layout.span}). */
    static final Set<String> SPANS = Set.of("full", "half");
    /** An item whose app just reported something is looked up there again no sooner than this; any other after {@link #SOURCE_CHECK}. */
    static final long SOURCE_CHECK_SOON = 60_000L, SOURCE_CHECK = 60 * 60_000L;
    static final Set<String> INTENTS = Set.of("ask-taku", "open-app", "open-url", "reply-email", "dismiss", "none");
    static final String PREFIX = "rec.connector.", ICON = "asset:feed/icons/sparkle-8.svg", CATALOG = GenUiGuide.CATALOG;
    /** A project's source and params travel as one command argument, which the kernel holds to 128 KB. */
    static final int MAX_BODY_BYTES = 96 * 1024;
    static final int MAX_CARD_CHARS = 100_000, MAX_ACTIONS_KEPT = 500, MAX_ITEMS = 1000, MAX_REPLIES_KEPT = 200;
    /** A tracked item's check that the event bus did not take is offered again after this, doubling up to {@link #MAX_CHECK_RETRY}. */
    static final long CHECK_RETRY = MINUTE, MAX_CHECK_RETRY = HOUR;
    /** An item with no live card that has not changed for this long is forgotten. */
    static final long ITEM_RETENTION = 7 * DAY;

    private final File directory;
    private final Feed feed;
    private final Projects projects;
    private final Connectors.Clock clock;
    private final Supplier<ZoneId> zone;
    private JSONObject state;

    ConnectorFeed(File directory, Feed feed, Projects projects, Connectors.Clock clock, Supplier<ZoneId> zone) {
        this.directory = directory;
        this.feed = feed;
        this.projects = projects;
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
        JSONObject items = open(account, guard).getJSONObject("items");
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
        changed(item).put("disposition", disposition).put("updatedAt", now).put("judgedDay", day(now)).remove("checkReason");
        for (String field : new String[] {"title", "summary"}) if (args.has(field)) item.put(field, cut(args.optString(field), field.equals("title") ? 160 : 400));
        if (args.has("state")) item.put("state", cut(args.optString("state"), 200));
        item.put("judgedState", item.optString("state"));
        for (String field : new String[] {"startsAt", "endsAt", "dueAt"}) if (args.has(field)) item.put(field, time(args.opt(field), field));
        if (check >= 0) item.put("nextCheckAt", check);
        return item;
    }

    /** The item was judged, retracted or acted on: a card compiled from what it was before is out of date ({@link Draft#basis}). */
    private static JSONObject changed(JSONObject item) throws Exception {
        return item.put("revision", item.optLong("revision") + 1);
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
            if (item.optLong(field) > 0) view.put(field, local(item.getLong(field)));
        if (!item.optString("checkReason").isEmpty()) view.put("checkReason", item.getString("checkReason"));
        if (item.optBoolean("goneAtSource")) view.put("goneAtSource", true);
        view.put("judgedToday", day(now).equals(item.optString("judgedDay"))).put("updatedAt", item.optLong("updatedAt")).put("revision", item.optLong("revision"));
        JSONArray removed = item.optJSONArray("removedStates");
        if (removed != null && removed.length() > 0) view.put("removedByUserInStates", removed);
        return view;
    }

    // ---------------------------------------------------------------- cards

    /**
     * A card the checks let through, still without its body, and where it goes. {@code basis} is what
     * it was made from: the revision of each item it is about, and of the digest card it replaces.
     */
    private record Draft(String key, String app, String cardId, String state, JSONObject card, long[] window, long now, JSONObject members,
            Map<String, Long> basis) {}

    /** The checks of one kind of card against the present; changes nothing. */
    private interface Checks {
        Draft run() throws Exception;
    }

    /** Records on the items a card is about that it is being published. */
    private interface Tracking {
        void record(Draft draft) throws Exception;
    }

    /**
     * Publishes (or schedules) the card of one item. The agent gives {@code item}, {@code score}
     * (0 to 1), {@code title}, {@code summary}, the card's body (an NSH {@code project} and the
     * {@code params} it draws), its {@code actions}, an optional {@code pin}, its width
     * ({@code layout:{span}}, {@link #span}), the item's {@code state},
     * and when the card shows ({@code showAt}, now when left out) and goes ({@code expiresAt}),
     * which {@link #window} checks. The item's own times ({@code startsAt}, {@code endsAt},
     * {@code dueAt}) are kept with it, and do not move the card.
     */
    JSONObject publish(String account, JSONObject args, Guard guard) throws Exception {
        return compiled(() -> itemDraft(account, args, guard), args, draft -> {
            JSONObject trackArgs = new JSONObject(args.toString()).put("disposition", "card").put("state", draft.state());
            for (String field : new String[] {"project", "params", "actions", "pin", "layout", "score", "showAt", "expiresAt"}) trackArgs.remove(field);
            upsert(state.getJSONObject("items"), trackArgs, draft.now()).put("cardId", draft.cardId());
        });
    }

    private Draft itemDraft(String account, JSONObject args, Guard guard) throws Exception {
        long now = clock.now();
        String key = itemKey(args.optString("item")), app = appOf(key);
        JSONObject root = open(account, guard);
        guard.check(app);
        readActions(root, now, List.of(app), guard);
        JSONObject existing = root.getJSONObject("items").optJSONObject(key);
        String stateValue = cut(args.optString("state", existing == null ? "" : existing.optString("state")), 200);
        if (existing != null && contains(existing.optJSONArray("removedStates"), stateValue))
            throw new Rejected("REMOVED_BY_USER", "the user removed this item's card in this state; publish again only when the item changes");
        long[] window = window(args, now);
        halfOfDay(args, existing);
        JSONObject declared = args.optJSONObject("actions");
        for (Iterator<String> ids = declared == null ? java.util.Collections.emptyIterator() : declared.keys(); ids.hasNext(); ) {
            String id = ids.next();
            JSONObject intent = declared.optJSONObject(id) == null ? null : declared.getJSONObject(id).optJSONObject("intent");
            if (intent != null && intent.optString("type").equals("reply-email") && !intent.optString("app").equals(app))
                throw new Rejected("INVALID_CARD", "actions." + id + ": a reply-email card replies in its own item's app (" + app + ")");
        }
        String cardId = PREFIX + app + "." + digest(key);
        JSONObject card = envelope(cardId, appName(app), "bolt", args, window, now);
        if (app.equals("google-calendar")) {
            card.put("displayTimeZone", zone.get().getId());
            long start = args.has("startsAt") ? time(args.opt("startsAt"), "startsAt") : existing == null ? 0 : existing.optLong("startsAt");
            if (start > 0) card.put("eventStartMillis", start);
        }
        return new Draft(key, app, cardId, stateValue, card, window, now, null,
                Map.of(key, existing == null ? 0L : existing.optLong("revision")));
    }

    /** A clock time in a card's text: the hour, the minutes and, when written, a.m. or p.m.; never the time inside an ISO instant. */
    private static final Pattern CLOCK = Pattern.compile("(?<![\\d:])(?<!\\dT)(\\d{1,2}):(\\d{2})(?![\\d:])\\s?(?:([AaPp])\\.?\\s?[Mm]\\b)?");

    /**
     * A card's words are the agent's, and so is the hour in them. The one slip that can be seen here is an item's own
     * time said twelve hours off: "11:39 PM" for an event at 03:39Z on a phone in Shanghai, where it is 11:39 in the
     * morning (TAKU-618). A card that says an item's {@code startsAt}, {@code endsAt} or {@code dueAt} that way, and
     * nowhere as the device's clock has it, is refused with the right time. A time written without a.m. or p.m. below
     * 13:00 can be either and is never refused.
     */
    private void halfOfDay(JSONObject args, JSONObject existing) throws Exception {
        StringBuilder text = new StringBuilder();
        for (String field : new String[] {"title", "summary", "params", "pin"}) if (args.has(field)) text.append(args.opt(field)).append('\n');
        java.util.Set<Integer> said = new java.util.HashSet<>(), plain = new java.util.HashSet<>();
        for (Matcher clock = CLOCK.matcher(text); clock.find(); ) {
            int hour = Integer.parseInt(clock.group(1)), minute = Integer.parseInt(clock.group(2));
            if (hour > 23 || minute > 59) continue;
            if (clock.group(3) != null && hour >= 1 && hour <= 12) {
                int at = (hour % 12 + (clock.group(3).equalsIgnoreCase("p") ? 12 : 0)) * 60 + minute;
                said.add(at);
                plain.add(at);
            } else {
                said.add(hour * 60 + minute);
                if (hour == 0 || hour > 12) plain.add(hour * 60 + minute);
                else said.add((hour % 12 + 12) * 60 + minute);
                if (hour == 12) said.add(minute);
            }
        }
        if (plain.isEmpty()) return;
        for (String field : new String[] {"startsAt", "endsAt", "dueAt"}) {
            long at = args.has(field) ? time(args.opt(field), field) : existing == null ? 0 : existing.optLong(field);
            if (at <= 0) continue;
            ZonedDateTime here = Instant.ofEpochMilli(at).atZone(zone.get());
            int right = here.getHour() * 60 + here.getMinute(), wrong = (right + 720) % 1440;
            if (said.contains(right) || !plain.contains(wrong)) continue;
            throw new Rejected("WRONG_TIME", field + " is " + clock(right) + " (" + WALL.format(here) + ") in the device's time zone, " + zone.get().getId()
                    + ", and the card says " + clock(wrong) + ". Write the card's times from the events' localTimes and the items' own times; if "
                    + clock(wrong) + " is another time of the item, say " + clock(right) + " as well");
        }
    }

    private static final java.time.format.DateTimeFormatter WALL = java.time.format.DateTimeFormatter.ofPattern("EEE yyyy-MM-dd HH:mm", Locale.ENGLISH);

    /** Minutes of a day as a 12-hour clock says them: {@code 11:39 AM}. */
    private static String clock(int minutes) {
        int hour = minutes / 60;
        return (hour % 12 == 0 ? 12 : hour % 12) + ":" + String.format(Locale.ROOT, "%02d", minutes % 60) + (hour < 12 ? " AM" : " PM");
    }

    /**
     * An instant as the device's clock shows it, in the three forms a card may need, none of them to be worked out:
     * {@code local} (24-hour, with the weekday and the date: {@code Thu 2026-12-31 11:39}), {@code clock} (12-hour:
     * {@code 11:39 AM}), and {@code day} when it is {@code yesterday}, {@code today} or {@code tomorrow} at {@code now}.
     */
    static JSONObject wallClock(long at, ZoneId zone, long now) throws Exception {
        ZonedDateTime here = Instant.ofEpochMilli(at).atZone(zone);
        JSONObject out = new JSONObject().put("local", WALL.format(here)).put("clock", clock(here.getHour() * 60 + here.getMinute()));
        long days = java.time.temporal.ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), here.toLocalDate());
        if (days >= -1 && days <= 1) out.put("day", days < 0 ? "yesterday" : days == 0 ? "today" : "tomorrow");
        return out;
    }

    /**
     * The daily digest: one card for several items ({@code items}, keys of tracked items), with the
     * agent's {@code title}, {@code summary}, {@code project}, {@code params} and {@code actions}. One
     * digest a day; publishing it again the same day replaces it. Its times are fixed: it shows now
     * and expires at the next 08:00 ({@link #digestWindow}).
     */
    JSONObject digestCard(String account, JSONObject args, Guard guard) throws Exception {
        return compiled(() -> digestDraft(account, args, guard), args, draft -> {
            JSONObject items = state.getJSONObject("items");
            JSONArray keys = draft.members().getJSONArray("items");
            for (int index = 0; index < keys.length(); index++)
                changed(items.getJSONObject(keys.getString(index))).put("disposition", "digest").put("digestCard", draft.cardId())
                        .put("updatedAt", draft.now()).put("judgedDay", day(draft.now()));
        }).put("items", args.getJSONArray("items").length());
    }

    private Draft digestDraft(String account, JSONObject args, Guard guard) throws Exception {
        long now = clock.now();
        JSONObject root = open(account, guard), items = root.getJSONObject("items");
        JSONArray covered = args.optJSONArray("items");
        if (covered == null || covered.length() == 0 || covered.length() > 50) throw new Rejected("INVALID_ITEMS", "items lists 1 to 50 tracked item keys");
        if (args.has("showAt") || args.has("expiresAt"))
            throw new Rejected("FIXED_TIMES", "the digest shows now and expires at the next 08:00; leave out showAt and expiresAt");
        if (!span(args).equals("full")) throw new Rejected("INVALID_CARD", "the digest is a list and takes the whole row; leave out layout");
        List<String> keys = new ArrayList<>();
        java.util.TreeSet<String> sources = new java.util.TreeSet<>();
        for (int index = 0; index < covered.length(); index++) {
            String key = itemKey(covered.optString(index));
            if (!items.has(key)) throw new Rejected("UNKNOWN_ITEM", key + " is not tracked; track it first");
            guard.check(appOf(key));
            keys.add(key);
            sources.add(appOf(key));
        }
        readActions(root, now, sources, guard);
        JSONObject declared = args.optJSONObject("actions");
        if (declared != null && declared.toString().contains("\"reply-email\""))
            throw new Rejected("INVALID_CARD", "the digest offers no reply; reply-email belongs on an item's own card");
        long[] window = digestWindow(now);
        String day = day(now), cardId = PREFIX + "digest." + day.replace("-", "");
        // The digest's member items and their apps, so switching an app off or disconnecting it takes the digest down too.
        JSONObject members = new JSONObject().put("items", new JSONArray(keys)).put("sources", new JSONArray(sources));
        // Nothing but the card itself remembers that the user took a digest down, so its publication is part of what this one is made from.
        Map<String, Long> basis = new java.util.HashMap<>();
        for (String key : keys) basis.put(key, items.getJSONObject(key).optLong("revision"));
        JSONObject current = root.getJSONObject("cards").optJSONObject(cardId);
        basis.put(cardId, current == null || current.optString("pending").equals("retract") ? 0L : current.optLong("revision"));
        return new Draft("digest:" + day, "digest", cardId, day, envelope(cardId, "Taku", "list", args, window, now), window, now, members, basis);
    }

    /**
     * Publishes one card with its project compiled, the single way for an item's card and the digest.
     * The checks run first, so what they refuse is never compiled. Compiling takes seconds and holds
     * no lock, so they run again before anything changes: the account signed in, the app's switch and
     * what the user did with the card up to now. A card whose items were judged again, retracted or
     * acted on meanwhile is out of date, whatever the checks still allow, and is not published.
     */
    private JSONObject compiled(Checks checks, JSONObject args, Tracking tracking) throws Exception {
        Draft drawn;
        synchronized (this) {
            drawn = checks.run();
        }
        JSONObject ui = body(drawn, args);
        synchronized (this) {
            Draft draft = checks.run();
            if (!draft.card().optString("displayTimeZone").equals(drawn.card().optString("displayTimeZone")))
                throw new Rejected("STALE_TURN", "device time zone changed while compiling; read local times again and republish");
            if (!draft.basis().equals(drawn.basis()))
                throw new Rejected("STALE_TURN", "what this card is about was changed, retracted or removed by the user while it was compiled; nothing was published. Read items and judge again");
            if (draft.card().put("ui", ui).toString().length() > MAX_CARD_CHARS)
                throw new Rejected("CARD_TOO_LARGE", "the card is larger than " + MAX_CARD_CHARS + " characters");
            tracking.record(draft);
            return place(draft);
        }
    }

    /** A template for opening an event must not silently turn its Open button into a dismissal. */
    private void checkDismissals(JSONObject actions, JSONObject project) throws Exception {
        JSONObject files = project.optJSONObject("files");
        for (String id : keys(actions)) {
            JSONObject action = actions.getJSONObject(id);
            if (!"dismiss".equals(action.getJSONObject("intent").optString("type"))) continue;
            String label = action.getString("label").strip().toLowerCase(Locale.ROOT);
            if (id.toLowerCase(Locale.ROOT).matches("(open|view).*") || label.matches("(open|view|打开|查看).*"))
                throw new Rejected("INVALID_CARD", "Use a distinct dismiss ID and dismissal label, not an Open action on a cancelled event.");
            if (files == null) files = projects.files(project);
            Pattern binding = Pattern.compile("\\bactions\\s*\\??(?:\\.\\s*" + Pattern.quote(id)
                    + "|\\.?\\[\\s*['\"]" + Pattern.quote(id) + "['\"]\\s*\\])\\s*\\??\\.\\s*label\\b");
            boolean bound = false;
            for (String name : keys(files)) {
                String source = files.optString(name);
                if (binding.matcher(source).find()) bound = true;
                for (Matcher used = ACTION_ID.matcher(source); used.find(); )
                    if (!actions.has(used.group(1))) throw new Rejected("INVALID_CARD", "This calendar template uses an undeclared action; supply a new project.");
            }
            if (!bound) throw new Rejected("INVALID_CARD", "Supply a calendar project with the button label bound to params.actions." + id + ".label, not a fixed template label.");
        }
    }

    /** The card's {@code ui}: its project, compiled, and the params the project draws. */
    private JSONObject body(Draft draft, JSONObject args) throws Exception {
        JSONObject source = source(args.getJSONObject("project")), params = params(args, draft.card().getJSONObject("actions"));
        if ((source.toString() + params).getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES)
            throw new Rejected("CARD_TOO_LARGE", "project and params are larger than " + MAX_BODY_BYTES / 1024 + " KB together");
        String presentationRef = "feed:" + draft.cardId();
        JSONObject built;
        try {
            if (draft.app().equals("google-calendar")) checkDismissals(draft.card().getJSONObject("actions"), source);
            built = projects.build(presentationRef, source);
        } catch (Refused refused) {
            throw new Rejected(refused.code, refused.getMessage());
        }
        return new JSONObject().put("catalog", CATALOG).put("project", new JSONObject().put("presentationRef", presentationRef)
                .put("projectId", built.getString("projectId")).put("projectRevision", built.getLong("projectRevision"))
                .put("artifactKey", built.getString("artifactKey")).put("buildId", built.getString("buildId")).put("params", params));
    }

    /** Takes an item's card down ({@code item}), or one card by its ID ({@code cardId}). {@code ignore:true} also stops tracking the item. */
    synchronized JSONObject retract(String account, JSONObject args, Guard guard) throws Exception {
        JSONObject root = open(account, guard), items = root.getJSONObject("items"), cards = root.getJSONObject("cards");
        String cardId = args.optString("cardId");
        JSONObject item;
        if (cardId.isEmpty()) {
            item = items.optJSONObject(itemKey(args.optString("item")));
            if (item == null) throw new Rejected("UNKNOWN_ITEM", "no such tracked item");
            cardId = item.optString("cardId");
            if (args.optBoolean("ignore")) item.put("disposition", "ignore");
        } else item = cards.has(cardId) ? items.optJSONObject(cards.getJSONObject(cardId).optString("item")) : null;
        // Also without a card: one may be compiling for the item right now.
        if (item != null) changed(item);
        if (cardId.isEmpty() || !cards.has(cardId)) {
            save();
            throw new Rejected("NO_CARD", "this item has no card");
        }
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
            if (card.optString("pending").equals("retract") || card.optLong("expiresAt") <= now) continue;
            JSONObject pin = card.optJSONObject("card") == null ? null : card.getJSONObject("card").optJSONObject("pin");
            rows.add(new JSONObject().put("cardId", id).put("item", card.optString("item")).put("app", card.optString("app"))
                    .put("line", pin == null ? "" : pin.optString("detail"))
                    .put("score", card.optDouble("score")).put("rank", card.optDouble("rank")).put("createdAt", card.optLong("createdAt"))
                    .put("showFrom", card.optLong("showFrom")).put("expiresAt", card.optLong("expiresAt"))
                    .put("project", projectRef(card)).put("shown", card.optBoolean("shown")).put("waiting", !card.optBoolean("shown") && card.optLong("showFrom") > now)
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
            keepRemoved(item, entry.optString("state"));
            changed(item).put("disposition", "ignore");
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

    /**
     * What happened to the cards, newest first: {@code published}, {@code opened}, {@code asked}, {@code done}, {@code replied},
     * {@code removed}, {@code pinned}, and {@code gone} for a card taken down because its item was cancelled in its app.
     */
    synchronized JSONArray actions(String account, int limit) throws Exception {
        JSONArray actions = load(account).getJSONArray("actions");
        JSONArray out = new JSONArray();
        for (int index = actions.length() - 1; index >= 0 && out.length() < limit; index--) out.put(actions.get(index));
        return out;
    }

    /** What a kept card draws ({@code ui}); empty when the entry cannot be read. */
    private static JSONObject body(JSONObject entry) {
        JSONObject card = entry.optJSONObject("card"), ui = card == null ? null : card.optJSONObject("ui");
        return ui == null ? new JSONObject() : ui;
    }

    /** The project a card draws, as {@code publish} takes it to draw another card with it; null for a card of the retired format. */
    private static JSONObject projectRef(JSONObject entry) throws Exception {
        JSONObject project = body(entry).optJSONObject("project");
        return project == null ? null : new JSONObject().put("projectId", project.getString("projectId")).put("projectRevision", project.getLong("projectRevision"));
    }

    private JSONObject place(Draft draft) throws Exception {
        String cardId = draft.cardId();
        JSONObject card = draft.card();
        long[] window = draft.window();
        long now = draft.now();
        JSONObject cards = state.getJSONObject("cards");
        JSONObject before = cards.optJSONObject(cardId);
        // Every publication has its own revision, never reused (not even after the card went), so the
        // Home Feed's action frames and a reply sheet name the very card the user saw.
        long revision = state.optLong("revision") + 1;
        state.put("revision", revision);
        card.put("revision", revision);
        JSONObject entry = new JSONObject().put("cardId", cardId).put("item", draft.key()).put("app", draft.app()).put("state", draft.state()).put("revision", revision)
                .put("score", card.getDouble("score")).put("rank", card.getDouble("rank")).put("createdAt", now)
                .put("showFrom", window[0]).put("expiresAt", window[1]).put("card", card)
                .put("shown", before != null && before.optBoolean("shown")).put("pending", "");
        if (draft.members() != null) entry.put("members", draft.members());
        // The publication the Feed holds until this one reaches it: the one the user still sees, and may remove.
        if (before != null) entry.put("replaces", before.has("replaces") ? before.getJSONObject("replaces")
                : new JSONObject().put("revision", before.optLong("revision")).put("state", before.optString("state")));
        cards.put(cardId, entry);
        if (window[0] <= now) show(entry);
        else if (entry.optBoolean("shown")) {
            // A card already on the Feed whose new state belongs later comes down until then.
            if (withdrawFromFeed(entry)) entry.put("shown", false);
            else entry.put("pending", "hide");
        }
        if (cards.optJSONObject(cardId) != entry) {
            save();
            throw new Rejected("REMOVED_BY_USER", "the user removed this card just now; it was not published again. If the item changed since that card, it comes back to be judged");
        }
        if (before == null) record(now, cardId, draft.key(), draft.app(), "published");
        save();
        JSONObject answer = new JSONObject().put("cardId", cardId).put("showFrom", local(window[0]))
                .put("expiresAt", local(window[1])).put("shown", entry.optBoolean("shown"))
                .put("waiting", window[0] > now).put("replaced", before != null).put("rank", entry.getDouble("rank")).put("revision", revision)
                .put("project", projectRef(entry));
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
     * The Home Feed card ({@code taku.feed-card/1}) from the agent's parts, after checking them, still
     * without its body ({@link #body}). Its rank comes from the agent's score, on the scale every card of
     * Taku's has ({@link FeedRank}); {@code glyph} is the pin's icon when the agent gives no pin.
     */
    private JSONObject envelope(String cardId, String appName, String glyph, JSONObject args, long[] window, long now) throws Exception {
        if (!args.has("score")) throw new Rejected("MISSING_SCORE", "score is a number from 0 to 1");
        double score = args.optDouble("score");
        if (Double.isNaN(score) || score < 0 || score > 1) throw new Rejected("INVALID_SCORE", "score is a number from 0 to 1");
        String title = cut(args.optString("title"), 120), summary = cut(args.optString("summary"), 200);
        if (title.isEmpty() || summary.isEmpty()) throw new Rejected("MISSING_TEXT", "title and summary are required (summary at most 200 characters)");
        JSONObject actions = args.optJSONObject("actions") == null ? new JSONObject() : args.getJSONObject("actions");
        List<String> issues = check(args.optJSONObject("project"), args.has("params") ? args.optJSONObject("params") : new JSONObject(), actions);
        if (!issues.isEmpty()) throw new Rejected("INVALID_CARD", String.join("; ", issues.subList(0, Math.min(issues.size(), 8))));
        JSONObject pin = args.optJSONObject("pin");
        if (pin == null) pin = new JSONObject().put("label", cut(appName, 24)).put("detail", cut(title, 32))
                .put("icon", new JSONObject().put("kind", "pixel").put("glyph", glyph));
        else pin = checkedPin(pin);
        double rank = FeedRank.of(score, now);
        return new JSONObject().put("schema", "taku.feed-card/1").put("id", cardId)
                .put("source", new JSONObject().put("id", "agent").put("app", cut(appName, 40)).put("icon", ICON))
                .put("layout", new JSONObject().put("span", span(args)).put("surface", "card"))
                .put("rank", rank).put("score", score).put("createdAt", now).put("showAt", window[0]).put("expiresAt", window[1]).put("pinned", false)
                .put("summary", summary).put("pin", pin).put("actions", actions);
    }

    /**
     * How wide the card is, as the agent asked ({@code layout:{span}}): {@code full}, the whole row and what it is
     * without a word, or {@code half}, a square that Home sets beside the next half card. Nothing else of the frame is
     * the agent's to choose, and anything else is refused, not passed over, so it never believes in a width it did not get.
     */
    static String span(JSONObject args) {
        if (!args.has("layout") || args.isNull("layout")) return "full";
        JSONObject layout = args.optJSONObject("layout");
        String span = layout == null ? "" : layout.optString("span");
        if (layout == null || layout.length() != 1 || !SPANS.contains(span))
            throw new Rejected("INVALID_CARD", "layout is {span:\"full\"} or {span:\"half\"}; a reminder card chooses nothing else of its frame");
        return span;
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

    /** The component library the agent writes a card with ({@link Projects#library}); a refusal is the agent's to read. */
    JSONObject library() throws Exception {
        try {
            return projects.library();
        } catch (Refused refused) {
            throw new Rejected(refused.code, refused.getMessage());
        }
    }

    /** An action ID written out in a source: {@code host.call("taku.action", {actionId: "open"})}. */
    private static final Pattern ACTION_ID = Pattern.compile("\\bactionId[\"']?\\s*:\\s*[\"'`]([^\"'`]+)[\"'`]");
    /** A string in a source that starts with a remote address. */
    private static final Pattern REMOTE = Pattern.compile("[\"'`]\\s*(?:https?|ftp|wss?)://", Pattern.CASE_INSENSITIVE);

    /**
     * The checks the task service makes before the project is compiled: a source or an earlier
     * project, buttons that name a declared action, actions with a known intent and its fields,
     * label lengths, and no remote address in the body (it is drawn without a network, and an address
     * could carry what the agent read off the device). The compiler checks the source itself, and the
     * Home Feed refuses an action the card does not declare.
     */
    static List<String> check(JSONObject project, JSONObject params, JSONObject actions) {
        List<String> issues = new ArrayList<>();
        JSONObject files = project == null ? null : project.optJSONObject("files");
        boolean earlier = project != null && !project.optString("projectId").isBlank() && project.optLong("projectRevision") > 0;
        if (files == null && !earlier)
            issues.add("project is {files:{\"App.tsx\": source}}, or {projectId, projectRevision} of a card published before");
        if (files != null && files.length() == 0) issues.add("project.files holds the source, App.tsx first");
        for (Iterator<String> names = files == null ? java.util.Collections.emptyIterator() : files.keys(); names.hasNext(); ) {
            String name = names.next();
            if (!(files.opt(name) instanceof String source)) { issues.add(name + " is the file's text"); continue; }
            if (REMOTE.matcher(source).find()) issues.add(name + NO_REMOTE);
            for (Matcher used = ACTION_ID.matcher(source); used.find(); )
                if (!actions.has(used.group(1))) issues.add(name + ": dispatches undeclared action " + used.group(1));
        }
        if (params == null) issues.add("params is an object");
        else {
            if (params.has("actions")) issues.add("params.actions is filled in from actions; leave it out");
            remote("params", params, issues);
        }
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
        return issues;
    }

    /**
     * What goes to the compiler: the source, or the reference to an earlier project, and nothing else
     * the agent may have added. The source was written from outside text, so it is not offered to
     * other conversations ({@code genui/projects/find}).
     */
    private static JSONObject source(JSONObject project) throws Exception {
        JSONObject source = new JSONObject();
        String[] fields = project.optJSONObject("files") == null ? new String[] {"projectId", "projectRevision"} : new String[] {"entry", "files", "assets"};
        for (String field : fields) if (project.has(field)) source.put(field, project.get(field));
        return source.has("files") ? source.put("purpose", "Automatic reminders card").put("reusable", false).put("sourceIndependentOfConversation", false) : source;
    }

    /** What the project draws: the agent's params, and each action's label, so buttons read as the card's actions do. */
    private static JSONObject params(JSONObject args, JSONObject actions) throws Exception {
        JSONObject labels = new JSONObject();
        for (Iterator<String> ids = actions.keys(); ids.hasNext(); ) {
            String id = ids.next();
            labels.put(id, new JSONObject().put("label", actions.getJSONObject(id).getString("label")));
        }
        return new JSONObject(args.has("params") ? args.getJSONObject("params").toString() : "{}").put("actions", labels);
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

    private static final String NO_REMOTE = ": no remote addresses in the card body (a link the user taps is an open-url action)";

    /** Params that point at a remote resource are refused; a link the user taps is an action, not a param. */
    private static void remote(String name, Object value, List<String> issues) {
        if (value instanceof JSONObject object) {
            for (Iterator<String> keys = object.keys(); keys.hasNext(); ) remote(name, object.opt(keys.next()), issues);
        } else if (value instanceof JSONArray array) {
            for (int index = 0; index < array.length(); index++) remote(name, array.opt(index), issues);
        } else if (value instanceof String text && text.matches("(?is)^\\s*(?:https?|ftp|wss?)://.*")) {
            String issue = name + NO_REMOTE;
            if (!issues.contains(issue)) issues.add(issue);
        }
    }

    // ---------------------------------------------------------------- the Home Feed

    private void show(JSONObject entry) throws Exception {
        try {
            JSONObject card = new JSONObject(entry.getJSONObject("card").toString());
            // The task service's own fields stay here; the Home Feed takes its card format.
            for (String field : new String[] {"score", "showAt"}) card.remove(field);
            JSONObject replaced = entry.optJSONObject("replaces");
            feed.call("feed/publish", new JSONObject().put("card", card)
                    .put("unlessRemovedSince", (replaced == null ? entry : replaced).optLong("revision")));
            entry.put("shown", true).put("pending", "").remove("refused");
            entry.remove("replaces");
        } catch (Refused refused) {
            if (refused.code.equals("CARD_REMOVED")) {
                removedOnFeed(entry);
                return;
            }
            entry.put("pending", "refused").put("refused", refused.code);
            System.err.println("Feed card refused: " + refused.code);
        } catch (Exception unavailable) {
            entry.put("pending", "publish");
            System.err.println("Feed card not published yet: " + unavailable.getMessage());
        }
    }

    /**
     * The user removed the card after its actions were last read. The Feed's events say which
     * publication and how; its refusal alone stands when they cannot be read.
     */
    private void removedOnFeed(JSONObject entry) throws Exception {
        String cardId = entry.getString("cardId");
        long now = clock.now();
        readActions(state, now);
        if (state.getJSONObject("cards").optJSONObject(cardId) != entry) return;
        JSONObject replaced = entry.optJSONObject("replaces");
        record(now, cardId, entry.optString("item"), entry.optString("app"), "removed");
        takenDown(entry, (replaced == null ? entry : replaced).optString("state"), false, now);
    }

    /**
     * The user took down the publication of {@code entry} that showed {@code state}: the card goes and
     * does not come back in that state. A later state that had not reached the Feed goes with it,
     * and its item comes back to be judged, since the user has not seen it.
     */
    private void takenDown(JSONObject entry, String shownState, boolean done, long now) throws Exception {
        String cardId = entry.getString("cardId");
        JSONObject item = state.getJSONObject("items").optJSONObject(entry.optString("item"));
        if (item != null) {
            keepRemoved(item, shownState);
            if (!shownState.equals(entry.optString("state"))) item.put("disposition", "track").put("nextCheckAt", now);
            else if (done) item.put("disposition", "ignore");
            changed(item).remove("cardId");
        }
        state.getJSONObject("cards").remove(cardId);
    }

    private static void keepRemoved(JSONObject item, String shownState) throws Exception {
        JSONArray removed = item.optJSONArray("removedStates") == null ? new JSONArray() : item.getJSONArray("removedStates");
        if (!contains(removed, shownState)) removed.put(shownState);
        while (removed.length() > 20) removed.remove(0);
        item.put("removedStates", removed);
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
     * Brings the cards in line with what the Home Feed holds, whoever changed it. What the user does on Home comes with
     * its event stream ({@link #readActions}), which names the publication they saw. A card that an agent or a command
     * removed ({@code feed/remove}), that was retracted from outside or that went with a Feed reset is in no event
     * read here, and was counted as shown for as long as it would have stayed. So the Feed itself is asked
     * ({@code feed/list}: the cards and pins it shows, and the IDs removed from it): a card it took as removed is
     * removed, as when the user does it, and does not come back in that state; one it does not hold at all is forgotten.
     *
     * <p>Returns null when the cards are in line, else why they could not be brought there.
     */
    private String followFeed(JSONObject root, long now) {
        JSONObject cards = root.optJSONObject("cards");
        List<String> shown = new ArrayList<>();
        for (String id : cards == null ? List.<String>of() : keys(cards)) {
            JSONObject entry = cards.optJSONObject(id);
            // One past its time is withdrawn by the tend, and the Feed stopped listing it by itself.
            if (entry != null && entry.optBoolean("shown") && !entry.optString("pending").equals("retract") && entry.optLong("expiresAt") > now) shown.add(id);
        }
        if (shown.isEmpty()) return null;
        try {
            JSONObject listed = feed.call("feed/list", new JSONObject());
            // A Feed that is still loading, or failed to, does not yet say what it holds.
            if (listed.optBoolean("loading") || !listed.isNull("error") && !listed.optString("error").isEmpty()) return "FEED_LOADING";
            Set<String> held = new java.util.HashSet<>(), removed = new java.util.HashSet<>();
            for (String list : new String[] {"cards", "pins"}) {
                JSONArray rows = listed.optJSONArray(list);
                if (rows == null) return "INVALID_LIST";
                for (int index = 0; index < rows.length(); index++) held.add(rows.getJSONObject(index).optString("id"));
            }
            JSONArray gone = listed.optJSONArray("removed");
            for (int index = 0; gone != null && index < gone.length(); index++) removed.add(gone.optString(index));
            // The user may have removed one since the events were read: theirs is recorded as theirs first.
            for (String id : shown) if (removed.contains(id)) { readActions(root, now); break; }
            for (String id : shown) {
                JSONObject entry = cards.optJSONObject(id);
                if (entry == null) continue;
                JSONObject replaced = entry.optJSONObject("replaces");
                // A removed card stays listed while it leaves the screen.
                if (removed.contains(id)) {
                    record(now, id, entry.optString("item"), entry.optString("app"), "removed");
                    takenDown(entry, (replaced == null ? entry : replaced).optString("state"), false, now);
                } else if (!held.contains(id)) {
                    cards.remove(id);
                    JSONObject item = root.getJSONObject("items").optJSONObject(entry.optString("item"));
                    if (item != null) changed(item);
                    unlink(id);
                }
            }
            return null;
        } catch (Refused refused) {
            return refused.code;
        } catch (Exception unavailable) {
            return "FEED_UNAVAILABLE";
        }
    }

    /**
     * Housekeeping, every few minutes: shows cards whose time came, withdraws expired ones, retries
     * what could not reach the Feed, reads back what the user did and what else left the Feed, and
     * forgets old items. A null account changes nothing.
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
            if (readActions(root, now) == null) followFeed(root, now);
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
                        if (item != null && !item.optString("app").equals(app)) leaveDigest(item, now);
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

    /**
     * The device's time zone is now {@code zoneId}: a card says its times as the wall clock of the zone the phone left
     * ("Today 11:39 PM"), and its text is not redrawn. Every item with a card comes back to be judged at once, with the
     * reason, so the Feed agent publishes it again with the times of this zone. The digest goes at its next morning anyway.
     */
    synchronized void zoneChanged(String account, String zoneId) {
        if (account == null) return;
        try {
            long now = clock.now();
            JSONObject root = load(account), cards = root.getJSONObject("cards"), items = root.getJSONObject("items");
            for (String id : keys(cards)) {
                JSONObject entry = cards.getJSONObject(id), item = items.optJSONObject(entry.optString("item"));
                if (item == null || entry.optString("pending").equals("retract") || entry.optLong("expiresAt") <= now) continue;
                item.put("nextCheckAt", now).put("checkReason", "The device's time zone changed to " + zoneId
                        + ". This item's card states its times for the zone before: publish it again with its times in this zone, or retract it.");
            }
            save();
        } catch (Exception failure) {
            System.err.println("Feed cards not brought to the new time zone: " + failure.getMessage());
        }
    }

    /**
     * The items with a card (shown or waiting) that are due to be looked up again in their own app, each as
     * {@code item} (its key) and {@code revision}: those of {@code checkable} apps, {@link #SOURCE_CHECK_SOON} after the
     * last look when their app is one of {@code reported} (it just sent an event, and another of the same moment may have
     * been lost), else {@link #SOURCE_CHECK} after it. At most {@code limit}; returning one counts as looking it up.
     */
    synchronized List<JSONObject> dueAtSource(String account, Set<String> checkable, Set<String> reported, int limit) {
        List<JSONObject> due = new ArrayList<>();
        if (account == null || checkable.isEmpty()) return due;
        try {
            long now = clock.now();
            JSONObject root = load(account), cards = root.getJSONObject("cards"), items = root.getJSONObject("items");
            for (String id : keys(cards)) {
                JSONObject entry = cards.getJSONObject(id), item = items.optJSONObject(entry.optString("item"));
                if (item == null || !checkable.contains(entry.optString("app")) || item.optBoolean("goneAtSource")) continue;
                if (entry.optString("pending").equals("retract") || entry.optLong("expiresAt") <= now) continue;
                long last = item.optLong("sourceCheckedAt"), wait = reported.contains(entry.optString("app")) ? SOURCE_CHECK_SOON : SOURCE_CHECK;
                // A clock set back counts as time passed.
                if (last > 0 && now >= last && now - last < wait) continue;
                if (due.size() >= limit) break;
                item.put("sourceCheckedAt", now);
                due.add(new JSONObject().put("item", entry.getString("item")).put("revision", item.optLong("revision")));
            }
            if (!due.isEmpty()) save();
        } catch (Exception failure) {
            System.err.println("Feed cards not looked up at their source: " + failure.getMessage());
        }
        return due;
    }

    /**
     * {@code item}'s own app says it was cancelled or deleted, and no event said so here (one of several at once
     * was lost on the way). Its card states what is no longer true and goes now; the item comes back to be judged with
     * the reason, as the lost event would have brought it, so the Feed agent may still tell the user of the
     * cancellation. Nothing happens when the item was judged, retracted or acted on since {@code revision}.
     */
    synchronized boolean goneAtSource(String account, String key, long revision) {
        try {
            long now = clock.now();
            JSONObject root = load(account), item = root.getJSONObject("items").optJSONObject(key);
            String cardId = item == null ? "" : item.optString("cardId");
            if (cardId.isEmpty() || item.optLong("revision") != revision || !root.getJSONObject("cards").has(cardId)) return false;
            record(now, cardId, key, item.optString("app"), "gone");
            withdraw(cardId);
            changed(item).put("goneAtSource", true).put("disposition", "track").put("nextCheckAt", now)
                    .put("checkReason", appName(item.optString("app")) + " says this item was cancelled or deleted, and no event reported it. "
                            + "Its card was taken down. Publish a card only if the user still needs to hear of the cancellation; otherwise track it with disposition ignore.");
            save();
            return true;
        } catch (Exception failure) {
            System.err.println("Feed card of a cancelled item not withdrawn: " + failure.getMessage());
            return false;
        }
    }

    /** The digest that covered {@code item} went without the user: the item comes back to be judged for the next one. */
    private static void leaveDigest(JSONObject item, long now) throws Exception {
        item.remove("digestCard");
        if (item.optString("disposition").equals("digest")) item.put("nextCheckAt", now);
    }

    /**
     * Cards an earlier build saved in the retired {@code taku-feed-1} format. The Home Feed keeps the
     * ones it already has, but refuses new ones: a card that had not reached it yet goes, and its
     * items come back to be judged at once, so the Feed agent can publish them again. False when
     * there was none.
     */
    private boolean retireUnpublished(long now) throws Exception {
        boolean retired = false;
        JSONObject cards = state.getJSONObject("cards"), items = state.getJSONObject("items");
        for (String id : keys(cards)) {
            JSONObject entry = cards.getJSONObject(id);
            if (CATALOG.equals(body(entry).optString("catalog"))) continue;
            if (entry.optBoolean("shown") && !entry.optString("pending").equals("publish")) continue;
            JSONObject members = entry.optJSONObject("members"), item = items.optJSONObject(entry.optString("item"));
            JSONArray covered = members == null ? new JSONArray() : members.getJSONArray("items");
            if (item != null) item.put("nextCheckAt", now);
            for (int index = 0; index < covered.length(); index++) {
                JSONObject member = items.optJSONObject(covered.optString(index));
                if (member != null) leaveDigest(member, now);
            }
            withdraw(id);
            retired = true;
        }
        return retired;
    }

    /**
     * Counts for the status read: tracked items, the cards the Feed shows and those waiting for their time, and today's
     * user actions by type (opened, done, ...). A card counts as shown while the Home Feed holds it, whoever took it
     * off, and not past its time.
     */
    synchronized JSONObject status(String account) throws Exception {
        long now = clock.now();
        JSONObject root = load(account);
        // Today's actions and the Feed as they are now, not as the last tend (every few minutes) saw them.
        String syncError = readActions(root, now);
        if (syncError == null) syncError = followFeed(root, now);
        save();
        int shown = 0, waiting = 0;
        JSONObject cards = root.getJSONObject("cards");
        for (String id : keys(cards)) {
            JSONObject card = cards.getJSONObject(id);
            if (card.optString("pending").equals("retract") || card.optLong("expiresAt") <= now) continue;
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

    /**
     * {@link #readActions(JSONObject, long)} for a card of {@code apps} about to be published. The read
     * crosses processes and can take many seconds, long enough to sign out, switch accounts or switch
     * an app off, so what the guard allowed before it is asked again before anything is made of it.
     */
    private void readActions(JSONObject root, long now, Iterable<String> apps, Guard guard) {
        readActions(root, now);
        for (String app : apps) guard.check(app);
    }

    private void applyActions(JSONObject root, JSONArray events, long now) {
        JSONObject cards = root.optJSONObject("cards");
        if (cards == null) return;
        for (int index = 0; index < events.length(); index++) {
            JSONObject frame = events.optJSONObject(index);
            if (frame == null || !"gui".equals(frame.optString("origin"))) continue;
            String cardId = frame.optString("cardId"), op = frame.optString("op");
            JSONObject entry = cards.optJSONObject(cardId);
            if (entry == null) continue;
            // The user acted on the card they saw: this publication, or the one it replaces while it has
            // not reached the Feed. A frame of any earlier one neither records against nor removes it.
            JSONObject replaced = entry.optJSONObject("replaces");
            if (!(frame.opt("revision") instanceof Number seen)) continue;
            JSONObject shown = seen.longValue() == entry.optLong("revision") ? entry : replaced != null && seen.longValue() == replaced.optLong("revision") ? replaced : null;
            if (shown == null) continue;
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
                if (action.equals("removed") || action.equals("done")) takenDown(entry, shown.optString("state"), action.equals("done"), now);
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

    /**
     * A time as the agent is given it: the instant, written as the wall clock of the device's zone with its offset
     * ({@code 2026-12-31T11:39+08:00}), so the local hour is read off it and never worked out.
     */
    private String local(long at) {
        return Instant.ofEpochMilli(at).atZone(zone.get()).toOffsetDateTime().toString();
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

    /**
     * The cards of the turn's account, for a write of the Feed agent. The guard goes first: opening
     * them for an account that is no longer signed in would withdraw and forget what belongs to the
     * one that is.
     */
    private JSONObject open(String account, Guard guard) throws Exception {
        guard.check(null);
        return load(account);
    }

    private JSONObject load(String account) throws Exception {
        boolean opened = state == null;
        if (opened) {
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
        if (opened && retireUnpublished(clock.now())) save();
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
