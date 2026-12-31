package org.agentos.assistant;

import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.agentos.lab.ContentSignals;
import org.json.JSONArray;
import org.json.JSONObject;

/** A read-only merge of live source pages. No activity log or raw message data is retained. */
final class ActivityHistoryStore {
    interface Source {
        JSONObject page(String source, long from, long to, int limit, int offset, String packageName) throws Exception;
    }

    private static final int PAGE_SIZE = 50, MAX_PAGES = 20;
    static final int SCAN_LIMIT = PAGE_SIZE * MAX_PAGES;
    private static final Set<String> INPUTS = Set.of("from", "to", "preset", "types", "query", "packageName", "limit", "offset");
    private static final Set<String> DEFAULT_TYPES = Set.of("app_session", "file_added", "screenshot", "photo_added", "video_added", "call");
    private static final Set<String> EXPLICIT = Set.of("sms", "recording_added", "visit", "note_saved",
            "item_saved", "page_visited", "bookmark_added", "task_completed");
    private static final Set<String> MEDIA_TYPES = Set.of("screenshot", "photo_added", "video_added");
    private static final List<String> SEARCH_FIELDS = List.of("type", "packageName", "appLabel", "displayName",
            "album", "mimeType", "collection", "callType", "smsType", "label", "title", "domain");

    static JSONObject query(JSONObject input, Source source) throws Exception {
        for (var keys = input.keys(); keys.hasNext(); )
            if (!INPUTS.contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
        ZoneId zone = ZoneId.systemDefault();
        long now = System.currentTimeMillis();
        var window = NativeAppAccess.resolveTimeWindow(input, zone, now, "today");
        long from = window.from(), to = input.has("to") ? window.to() : Math.min(now, window.to());
        if (from < 1 || from >= to || to > now || to - from > 31L * 86_400_000)
            throw new IllegalArgumentException("INVALID_TIME_RANGE");
        int offset = NativeAppAccess.parseOffset(input), limit = NativeAppAccess.parseLimit(input, 20, 50);
        String pkg = null;
        if (input.has("packageName")) {
            try { pkg = ContentSignals.usagePackage(input); }
            catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("INVALID_APP_PACKAGE"); }
        }
        Set<String> types = types(input, pkg);
        Object raw = input.has("query") ? input.opt("query") : "";
        if (!(raw instanceof String text) || text.length() > 256 || text.indexOf('\0') >= 0)
            throw new IllegalArgumentException("INVALID_QUERY");
        String query = text.strip().toLowerCase(Locale.ROOT);

        // Equal timestamps preserve this source order and each source's own stable tie-break.
        // Photos precede files so a downloaded image retains its more specific classification.
        List<Run> runs = new ArrayList<>();
        if (types.contains("app_session")) runs.add(new Run("app_usage", "Foreground sessions may include Agent virtual displays."));
        if (!Collections.disjoint(types, MEDIA_TYPES))
            runs.add(new Run("photos", "MediaStore addition time does not establish capture time."));
        if (types.contains("file_added"))
            runs.add(new Run("files", "MediaStore addition to Downloads does not establish a download."));
        if (types.contains("call")) runs.add(new Run("calls", "Call log metadata only."));
        if (types.contains("recording_added")) runs.add(new Run("recorder", "Recording library addition, not recording start."));
        if (types.contains("sms")) runs.add(new Run("sms", "Message metadata only."));

        if (types.contains("visit")) runs.add(new Run("visits", "Observed stops; timeMs may be clipped. Unknown end is not departure."));
        if (types.contains("note_saved") || types.contains("item_saved"))
            runs.add(new Run("notebook", "Notebook save timestamps, not capture or viewing times."));
        if (types.contains("page_visited")) runs.add(new Run("surf", "Surf retained history, not proof of who opened a page."));
        if (types.contains("bookmark_added")) runs.add(new Run("bookmarks", "Surf bookmarks still present."));
        if (types.contains("task_completed")) runs.add(new Run("tasks", "Device task completion markers, not proof of a real-world outcome."));
        JSONObject sources = new JSONObject();
        boolean partial = false, more = false;
        for (Run run : runs) {
            if (!run.load(source, from, to, pkg) || "partial".equals(run.info.optString("status"))) partial = true;
            sources.put(run.name, run.info);
        }

        JSONArray items = new JSONArray();
        Set<String> seen = new HashSet<>();
        while (true) {
            Run latest = null;
            for (Run run : runs) {
                if (!run.rows.isEmpty() && (latest == null || run.rows.peek().time > latest.rows.peek().time))
                    latest = run;
            }
            if (latest == null) break;
            Event event = latest.rows.remove();
            if (event.matches(types, query) && seen.add(event.key) && seen.size() > offset) {
                if (items.length() == limit) { more = true; break; }
                items.put(event.item);
            }
            // No other source can safely advance past this point until we know this run's next time.
            if (latest.rows.isEmpty() && latest.next != null && !latest.load(source, from, to, pkg)) {
                partial = true;
                break;
            }
        }
        return new JSONObject().put("from", from).put("to", to).put("timezone", zone.getId())
                .put("items", items).put("limit", limit).put("offset", offset)
                .put("nextOffset", more && !partial ? offset + limit : JSONObject.NULL)
                .put("partial", partial).put("sources", sources);
    }

    private static Set<String> types(JSONObject input, String pkg) {
        if (!input.has("types")) return pkg == null ? DEFAULT_TYPES : Set.of("app_session");
        JSONArray values = input.optJSONArray("types");
        if (values == null || values.length() == 0) throw new IllegalArgumentException("INVALID_ACTIVITY_TYPES");
        Set<String> types = new HashSet<>();
        for (int i = 0; i < values.length(); i++) {
            if (!(values.opt(i) instanceof String type) || !(DEFAULT_TYPES.contains(type) || EXPLICIT.contains(type))
                    || pkg != null && !type.equals("app_session"))
                throw new IllegalArgumentException("INVALID_ACTIVITY_TYPES");
            types.add(type);
        }
        return types;
    }

    private static final class Run {
        final String name;
        final JSONObject info;
        final ArrayDeque<Event> rows = new ArrayDeque<>();
        Integer next = 0;
        int pages;
        long total = -1;
        long lastTime = Long.MAX_VALUE;

        Run(String name, String scope) throws Exception {
            this.name = name;
            info = new JSONObject().put("status", "ok").put("scope", scope);
        }

        boolean load(Source source, long from, long to, String pkg) throws Exception {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (pages++ == MAX_PAGES) {
                info.put("status", "scan_limit");
                return false;
            }
            try {
                JSONObject page = source.page(name, from, to, PAGE_SIZE, next, pkg);
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                JSONArray items = page.getJSONArray("items");
                checkPage(page, items.length());
                if (page.optBoolean("partial")) info.put("status","partial");
                if (name.equals("app_usage")) {
                    info.put("coverage", page.getString("coverage")).put("scope", page.getString("scope"));
                }
                for (int i = 0; i < items.length(); i++) {
                    Event event = project(name, items.getJSONObject(i));
                    if (event.time < from || event.time >= to || event.time > lastTime)
                        throw new IllegalStateException();
                    if (name.equals("app_usage") && (event.item.getLong("endMs") > to
                            || pkg != null && !pkg.equals(event.item.getString("packageName"))))
                        throw new IllegalStateException();
                    rows.add(event);
                    lastTime = event.time;
                }
                return true;
            } catch (SecurityException | InterruptedException | CancellationException denied) {
                throw denied;
            } catch (Exception failure) {
                if (Thread.currentThread().isInterrupted() || "OPERATION_CANCELLED".equals(failure.getMessage())
                        || "USAGE_USER_LOCKED".equals(failure.getMessage()) || "APP_NOT_ALLOWED".equals(failure.getMessage()))
                    throw failure;
                rows.clear();
                boolean limited = "USAGE_EVENT_LIMIT".equals(failure.getMessage()) || "RECORDING_SCAN_LIMIT".equals(failure.getMessage()) || "HISTORY_SCAN_LIMIT".equals(failure.getMessage());
                info.put("status", limited ? "scan_limit" : "unavailable");
                return false;
            }
        }

        /** A changed count or a gap in an offset sequence makes further merging unreliable. */
        private void checkPage(JSONObject page, int size) {
            if (size > PAGE_SIZE || !page.has("nextOffset")) throw new IllegalStateException();
            int end = next + size;
            boolean more = !page.isNull("nextOffset");
            if (more && (size == 0 || NativeAppAccess.integer(page.opt("nextOffset"), "INVALID_PAGE") != end))
                throw new IllegalStateException();
            // Calls use one-row lookahead and do not return a total.
            if (page.has("total")) {
                long count = NativeAppAccess.integer(page.opt("total"), "INVALID_PAGE");
                if (count < end || (count > end) != more || total >= 0 && count != total)
                    throw new IllegalStateException();
                total = count;
            }
            next = more ? end : null;
        }
    }

    private record Event(long time, String key, JSONObject item) {
        boolean matches(Set<String> types, String query) {
            if (!types.contains(item.optString("type"))) return false;
            if (query.isEmpty()) return true;
            for (String field : SEARCH_FIELDS)
                if (item.optString(field).toLowerCase(Locale.ROOT).contains(query)) return true;
            return false;
        }
    }

    /** Project an allowlist before matching. Never search raw source JSON, including SMS bodies or caller IDs. */
    private static Event project(String source, JSONObject row) throws Exception {
        JSONObject item = new JSONObject().put("source", source);
        long time, id;
        String type, key;
        switch (source) {
            case "visits", "notebook", "surf", "bookmarks", "tasks" -> {
                time = row.getLong("timeMs");
                String record = row.getString("id");
                type = switch (source) {
                    case "visits" -> "visit";
                    case "notebook" -> "knowledge".equals(row.getString("kind")) ? "note_saved" : "item_saved";
                    case "surf" -> "page_visited";
                    case "bookmarks" -> "bookmark_added";
                    default -> "task_completed";
                };
                item.put("type",type).put("timeMs",time).put("resourceId",record);
                if (source.equals("visits")) {
                    if (row.optBoolean("approximate")) item.put("approximate",true);
                    for (String field : List.of("placeId","label","labelSource","startMs","lastMs","endMs","durationMs","state"))
                        item.put(field,row.get(field));
                } else if (!source.equals("tasks")) {
                    item.put("title",row.optString("title"));
                    if (source.equals("surf") || source.equals("bookmarks")) item.put("domain",row.optString("domain"));
                }
                return new Event(time,source + ":" + record,item);
            }
            case "app_usage" -> {
                time = row.getLong("startMs");
                long end = row.getLong("endMs");
                String pkg = row.getString("packageName");
                if (end <= time || row.getLong("durationMs") != end - time) throw new IllegalStateException();
                item.put("type", "app_session").put("timeMs", time).put("packageName", pkg)
                        .put("appLabel", row.optString("appLabel")).put("startMs", time)
                        .put("endMs", end).put("durationMs", end - time);
                return new Event(time, pkg + ":" + time + ":" + end, item);
            }
            case "files", "photos" -> {
                if (row.optBoolean("isTrashed")) throw new IllegalStateException();
                time = row.getLong("dateAddedMs");
                item.put("timeBasis", "dateAddedMs").put("displayName", row.getString("displayName"))
                        .put("mimeType", row.optString("mimeType")).put("sizeBytes", row.getLong("sizeBytes"));
                if (source.equals("photos")) {
                    id = row.getLong("mediaId");
                    String kind = row.getString("mediaType");
                    type = switch (kind) {
                        case "video" -> "video_added";
                        case "image" -> MediaImageRows.screenshot(row.optString("relativePath")) ? "screenshot" : "photo_added";
                        default -> throw new IllegalStateException();
                    };
                    item.put("mediaType", kind).put("album", row.optString("album"));
                    if (kind.equals("video")) item.put("durationMs", row.getLong("durationMs"));
                } else {
                    id = row.getLong("fileId");
                    type = "file_added";
                    if (!"downloads".equals(row.getString("collection"))) throw new IllegalStateException();
                    item.put("collection", row.getString("collection"));
                }
                // Numeric IDs alone may be ambiguous across image and video collections.
                // A shared Downloads row has the same MediaStore metadata in both projections.
                key = "media:" + id + ":" + time + ":" + item.getString("mimeType") + ":"
                        + row.optString("relativePath") + item.getString("displayName");
            }
            case "calls" -> {
                id = row.getLong("callId");
                time = row.getLong("dateMs");
                type = "call";
                key = "call:" + id;
                item.put("callType", row.getString("type")).put("durationSec", row.getLong("durationSec"))
                        .put("isRead", row.getBoolean("isRead"));
            }
            case "recorder" -> {
                id = row.getLong("id");
                time = row.getLong("dateAddedMs");
                if (row.getBoolean("isTrashed")) throw new IllegalStateException();
                type = "recording_added";
                key = "recorder:" + id;
                item.put("displayName", row.getString("displayName")).put("durationMs", row.getLong("durationMs"))
                        .put("timeBasis", "dateAddedMs");
            }
            case "sms" -> {
                id = row.getLong("messageId");
                time = row.getLong("dateMs");
                type = "sms";
                key = "sms:" + id;
                item.put("smsType", row.getString("type")).put("isRead", row.getBoolean("isRead"));
            }
            default -> throw new IllegalArgumentException("INVALID_SOURCE");
        }
        if (id <= 0) throw new IllegalStateException();
        return new Event(time, key, item.put("type", type).put("timeMs", time).put("resourceId", id));
    }

    private ActivityHistoryStore() {}
}
