package org.agentos.memory;

import android.content.ComponentName;
import android.provider.Settings;
import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.agentos.notebook.NotebookSettings;
import org.agentos.notebook.NotebookStore;
import org.agentos.notebook.SensitiveText;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Reading and managing both stores as one library, for Memory's own pages and for trusted callers alike. {@code local}
 * is decided by the entry point, never by the request: only the phone's own pages may allow use without a further question.
 */
final class LibraryControls {
    static final Set<String> METHODS = Set.of("timeline", "libraryRestore", "profileSet", "personAllow", "planImport",
            "clearCaptures", "reminders", "setup", "saveSync");
    private static final int SAVE_SYNC_DAYS = 7;
    private static final int MAX_PAGE = 100, MAX_DEPTH = 5_000, MAX_IMPORT = 50, EXCERPT = 180;
    private final MemoryStore memory;
    private final NotebookStore notebook;

    LibraryControls(MemoryStore memory) {
        this.memory = memory;
        notebook = new NotebookStore(memory.context);
    }

    JSONObject call(String method, JSONObject p, boolean local) throws Exception {
        return switch (method) {
            case "timeline" -> read(local, recorded -> timeline(p, recorded, local));
            case "libraryRestore" -> restore(p);
            case "profileSet" -> p.has("key") ? memory.card.set(p.getString("key"), p.getString("value"), allowed(p, local))
                    : read(local, recorded -> new JSONObject().put("items", recorded ? memory.card.items(!local) : new JSONArray()));
            case "personAllow" -> {
                if (p.getBoolean("allowed") && !local) throw new SecurityException("MEMORY_USER_CONFIRMATION_REQUIRED");
                yield memory.card.allow(p.getString("name"), p.getBoolean("allowed"));
            }
            case "planImport" -> importPlans(p, local);
            case "clearCaptures" -> memory.clearCaptures();
            case "reminders" -> read(local, recorded -> reminders(recorded, local));
            case "saveSync" -> saveSync();
            case "setup" -> {
                if (!p.has("sources")) yield new JSONObject().put("needed", FirstSetup.needed(memory));
                if (!local) throw new SecurityException("MEMORY_USER_CONFIRMATION_REQUIRED");
                yield FirstSetup.confirm(memory, p.getJSONArray("sources"));
            }
            default -> throw new IllegalArgumentException("Unknown memory method: " + method);
        };
    }

    /** A grant the user has just confirmed on the Broker's own card. Nothing else gains the local pages' standing this way. */
    JSONObject confirmed(String method, JSONObject p) throws Exception {
        return switch (method) {
            case "profileSet" -> memory.card.set(p.getString("key"), p.getString("value"), p.getBoolean("allowUse"));
            case "personAllow" -> memory.card.allow(p.getString("name"), p.getBoolean("allowed"));
            default -> throw new IllegalArgumentException("Unknown memory method: " + method);
        };
    }

    /** The switch that lets the Agent query memory covers these readings too. Saved items have never been behind it. */
    private JSONObject read(boolean local, Reading reading) throws Exception {
        return local ? reading.of(true) : memory.withCurrentGrants(() -> reading.of(memory.granted("queryEnabled")));
    }

    private interface Reading { JSONObject of(boolean recorded) throws Exception; }

    private static boolean allowed(JSONObject p, boolean local) throws Exception {
        boolean allowed = p.optBoolean("allowUse", local);
        if (allowed && !local) throw new SecurityException("MEMORY_USER_CONFIRMATION_REQUIRED");
        return allowed;
    }

    /**
     * Newest first. {@code kind} and {@code source} are open sets: a reader shows a kind it does not know as plain text,
     * and {@code store} says where {@code id} is opened, so a new recorder needs no change here.
     */
    private JSONObject timeline(JSONObject p, boolean recorded, boolean local) throws Exception {
        int limit = Math.max(1, Math.min(MAX_PAGE, p.optInt("limit", 30))), offset = Math.max(0, p.optInt("offset", 0));
        if (offset + limit > MAX_DEPTH) throw new IllegalArgumentException("TIMELINE_PAGE_TOO_DEEP");
        String kind = p.optString("kind"), source = p.optString("source");
        long from = p.optLong("from", 0), to = p.optLong("to", Long.MAX_VALUE);
        JSONObject result = new JSONObject().put("recordsAvailable", recorded);
        List<JSONObject> rows = new ArrayList<>();
        try {
            rows.addAll(saved(kind, source, from, to, offset + limit + 1));
        } catch (IOException unavailable) {
            result.put("savedAvailable", false);
        }
        if (recorded) rows.addAll(recorded(kind, source, from, to, offset + limit + 1, local));
        rows.sort(Comparator.comparingLong((JSONObject row) -> row.optLong("at")).reversed());
        JSONArray page = new JSONArray();
        for (int i = offset; i < Math.min(rows.size(), offset + limit); i++) page.put(rows.get(i));
        result.put("items", page).put("offset", offset).put("more", rows.size() > offset + limit);
        if (offset == 0 && p.optBoolean("today")) {
            long midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
            JSONObject counts = new JSONObject();
            List<JSONObject> today = recorded ? recorded("", "", midnight, Long.MAX_VALUE, MAX_DEPTH, local) : new ArrayList<>();
            if (!result.has("savedAvailable")) today.addAll(saved("", "", midnight, Long.MAX_VALUE, MAX_DEPTH));
            for (JSONObject row : today) counts.put(row.getString("kind"), counts.optInt(row.getString("kind")) + 1);
            result.put("today", counts);
        }
        return result;
    }

    private interface Page<T> { List<T> read(int limit, int offset) throws Exception; }
    private interface Row<T> { JSONObject of(T value) throws Exception; }

    /** Filters are applied to each page read, so a filtered timeline is complete however sparse the matches are. */
    private static <T> List<JSONObject> collect(int wanted, String kind, String source, long to, Page<T> page, Row<T> row) throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        for (int offset = 0; rows.size() < wanted; offset += NotebookStore.MAX_PAGE_SIZE) {
            List<T> read = page.read(NotebookStore.MAX_PAGE_SIZE, offset);
            for (T value : read) {
                JSONObject item = row.of(value);
                if (rows.size() < wanted && item.getLong("at") < to && (kind.isEmpty() || kind.equals(item.getString("kind")))
                        && (source.isEmpty() || source.equals(item.getString("source")))) rows.add(item);
            }
            if (read.size() < NotebookStore.MAX_PAGE_SIZE) break;
        }
        return rows;
    }

    private List<JSONObject> saved(String kind, String source, long from, long to, int wanted) throws Exception {
        return collect(wanted, kind, source, to, (limit, offset) -> notebook.recent(null, from, limit, offset),
                entry -> new JSONObject().put("store", "notebook").put("id", entry.id).put("revision", entry.revision)
                        .put("kind", entry.kind.equals("knowledge") ? "note" : entry.kind)
                        .put("title", entry.title).put("text", entry.summary.isBlank() ? entry.description : entry.summary)
                        .put("source", entry.sourcePackage).put("sourceLabel", entry.sourceLabel)
                        .put("sourceRef", entry.sourceUrl == null ? "" : entry.sourceUrl)
                        .put("at", entry.savedAt).put("hasImage", entry.hasImage()));
    }

    private List<JSONObject> recorded(String kind, String source, long from, long to, int wanted, boolean local) throws Exception {
        return collect(wanted, kind, source, to, (limit, offset) -> {
            JSONArray page = memory.recent(null, from, limit, offset, local);
            List<JSONObject> rows = new ArrayList<>();
            for (int i = 0; i < page.length(); i++) rows.add(page.getJSONObject(i));
            return rows;
        }, record -> {
            String app = record.getString("source"), text = record.getString("text");
            return new JSONObject().put("store", "memory").put("id", record.getString("id")).put("revision", record.getInt("revision"))
                    .put("kind", app.equals(ChatTurn.SOURCE) ? "chat" : record.getString("page").equals("notification") ? "notification" : "screen")
                    .put("title", record.optString("title")).put("text", text.length() > EXCERPT ? text.substring(0, EXCERPT) : text)
                    .put("source", app).put("sourceLabel", "").put("sourceRef", record.getString("ref"))
                    .put("speaker", record.optString("speaker")).put("at", record.getLong("last_seen")).put("hasImage", false);
        });
    }

    private JSONObject restore(JSONObject p) throws Exception {
        String id = p.getString("id");
        switch (p.getString("store")) {
            case "memory" -> memory.restore(id);
            case "notebook" -> notebook.restoreEntries(List.of(id));
            default -> throw new IllegalArgumentException("INVALID_LIBRARY_STORE");
        }
        return new JSONObject().put("id", id).put("restored", true);
    }

    /**
     * Importing the same event twice leaves one entry. Events come from the calendar page or from an .ics file.
     * A file whose events were all skipped is an answer, not an error.
     */
    private JSONObject importPlans(JSONObject p, boolean local) throws Exception {
        List<JSONObject> events = new ArrayList<>();
        int skipped = 0;
        if (p.has("ics")) {
            CalendarFile.Result file = CalendarFile.read(p.getString("ics"), ZoneId.systemDefault());
            events.addAll(file.events());
            skipped = file.skipped();
        } else {
            JSONArray selected = p.getJSONArray("events");
            for (int i = 0; i < selected.length(); i++) events.add(selected.getJSONObject(i));
        }
        if (events.isEmpty() && skipped == 0 || events.size() > MAX_IMPORT) throw new IllegalArgumentException("INVALID_PLAN_IMPORT");
        boolean allow = allowed(p, local);
        JSONArray saved = new JSONArray();
        for (JSONObject event : events) {
            String title = event.getString("title").strip();
            ScheduleMemory.Slot slot;
            try {
                slot = ScheduleMemory.Slot.parse(event);
            } catch (IllegalArgumentException | java.time.DateTimeException unusable) {
                skipped++;
                continue;
            }
            if (title.isEmpty() || title.length() > ExplicitMemory.MAX_TEXT || SensitiveText.secret(title)) {
                skipped++;
                continue;
            }
            saved.put(memory.explicit.manual("import:" + MemoryStore.digest(title + "\n" + slot.start() + "\n" + slot.end()),
                    title, allow, slot));
        }
        return new JSONObject().put("items", saved).put("skipped", skipped);
    }

    private JSONObject reminders(boolean recorded, boolean local) throws Exception {
        JSONObject result = new JSONObject().put("recordsAvailable", recorded);
        if (recorded) result.put("conflicts", memory.conflictCards.snapshot());
        if (recorded) synchronized (memory) {
            result.put("suggestions", memory.query("nudges", new JSONObject(), !local).getJSONArray("items"))
                    .put("ongoing", memory.query("agenda", new JSONObject(), !local).getJSONArray("items"));
        }
        JSONArray nearby = new JSONArray();
        try {
            for (var entry : notebook.placeReminders())
                nearby.put(new JSONObject().put("id", entry.id).put("title", entry.title).put("savedAt", entry.savedAt));
        } catch (IOException unavailable) {
            result.put("savedAvailable", false);
        }
        return result.put("nearby", nearby);
    }

    /** Whether saves in other apps can be followed, and for each app its switch in {@code configure} and how many came in lately. */
    private JSONObject saveSync() throws Exception {
        JSONObject result = new JSONObject().put("accessibilityEnabled", accessibilityEnabled())
                .put("connected", ObservationService.current != null).put("days", SAVE_SYNC_DAYS);
        long from = System.currentTimeMillis() - SAVE_SYNC_DAYS * 86_400_000L;
        JSONArray apps = new JSONArray();
        for (SaveApp app : SaveApp.values()) {
            JSONObject row = new JSONObject().put("key", app.key).put("enabled", memory.prefs.getBoolean(app.key, false))
                    .put("packages", new JSONArray(new TreeSet<>(app.packages)));
            try {
                row.put("recent", notebook.found(app.packages, from));
            } catch (IOException unavailable) {
                result.put("savedAvailable", false);
            }
            apps.put(row);
        }
        return result.put("apps", apps);
    }

    private boolean accessibilityEnabled() {
        var settings = memory.context.getContentResolver();
        String enabled = Settings.Secure.getString(settings, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        ComponentName service = new ComponentName(memory.context, ObservationService.class);
        return Settings.Secure.getInt(settings, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1 && enabled != null
                && Arrays.stream(enabled.split(":")).anyMatch(name -> service.equals(ComponentName.unflattenFromString(name)));
    }

    /** One entry for every setting; {@code library} holds the saved library's own. Both halves are checked before either is written. */
    JSONObject configure(JSONObject p) throws Exception {
        if (p.has("testNow")) throw new SecurityException("Test time is available only for development diagnostics");
        JSONObject own = new JSONObject(p.toString());
        JSONObject library = (JSONObject) own.remove("library");
        if (library != null) NotebookSettings.validate(memory.context, library);
        memory.validate(own);
        // Memory goes first: a lock can still refuse it here, and the saved library must not have changed by then.
        JSONObject config = own.length() == 0 ? memory.config() : memory.configure(own);
        return config.put("library", library == null ? NotebookSettings.read(memory.context) : NotebookSettings.apply(memory.context, library));
    }
}
