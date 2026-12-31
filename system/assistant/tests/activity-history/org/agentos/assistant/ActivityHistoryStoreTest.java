package org.agentos.assistant;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.agentos.assistant.AppUsageSessionsLogic.Kind;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ActivityHistoryStoreTest {
    private static int checks;
    private static void check(boolean value, String reason) {
        checks++;
        if (!value) throw new AssertionError(reason);
    }

    private static JSONObject request(String... types) throws Exception {
        JSONObject request = new JSONObject().put("from", 1000).put("to", 9000);
        if (types.length > 0) request.put("types", new JSONArray(List.of(types)));
        return request;
    }

    private static final class Fixture implements ActivityHistoryStore.Source {
        final Map<String, List<JSONObject>> rows = new HashMap<>();
        final List<String> requests = new ArrayList<>();

        void add(String name, JSONObject row) {
            rows.computeIfAbsent(name, ignored -> new ArrayList<>()).add(row);
        }

        public JSONObject page(String name, long from, long to, int limit, int offset, String pkg) throws Exception {
            check(limit == 50, "Source limit");
            requests.add(name + ":" + offset);
            List<JSONObject> data = rows.getOrDefault(name, List.of());
            int end = Math.min(offset + limit, data.size());
            JSONObject page = new JSONObject().put("items", new JSONArray(data.subList(offset, end)))
                    .put("nextOffset", end == data.size() ? JSONObject.NULL : end);
            if (!name.equals("calls")) page.put("total", data.size());
            if (name.equals("app_usage")) page.put("coverage", "lower_bound").put("scope", "Includes Agent virtual displays.");
            return page;
        }

        JSONObject query(JSONObject input) throws Exception {
            return ActivityHistoryStore.query(input, this);
        }
    }

    private static JSONObject session() throws Exception {
        return new JSONObject().put("packageName", "org.example.reader").put("appLabel", "Reader")
                .put("startMs", 7000).put("endMs", 9000).put("durationMs", 2000);
    }

    private static JSONObject media(long id, long time, String name, String path) throws Exception {
        boolean video = name.endsWith(".mp4");
        return new JSONObject().put("fileId", id).put("mediaId", id).put("displayName", name)
                .put("dateModifiedMs", 9900).put("dateTakenMs", 100).put("dateAddedMs", time)
                .put("collection", "downloads")
                .put("mediaType", video ? "video" : "image").put("relativePath", path)
                .put("mimeType", video ? "video/mp4" : "image/png").put("durationMs", 3500)
                .put("sizeBytes", 800).put("album", "Holiday").put("readUri", "private");
    }

    private static JSONObject call(long id, long time) throws Exception {
        return new JSONObject().put("dateMs", time).put("callId", id).put("durationSec", 20)
                .put("type", "incoming").put("isRead", true).put("number", "617283").put("contactName", "private");
    }

    private static String status(JSONObject result, String source) throws Exception {
        return result.getJSONObject("sources").getJSONObject(source).getString("status");
    }

    private static void mixed() throws Exception {
        Fixture data = new Fixture();
        data.add("app_usage", session());
        data.add("app_usage", session());
        data.add("photos", media(27, 7000, "a.png", "Download/"));
        data.add("photos", media(24, 5000, "b.png", "Pictures/ScreenShots/"));
        data.add("photos", media(27, 3000, "c.mp4", "Pictures/Screenshots/"));
        data.add("files", media(27, 7000, "a.png", "Download/"));
        data.add("files", media(26, 7000, "d.png", "Download/"));
        data.add("calls", call(27, 7000));
        data.add("sms", new JSONObject().put("dateMs", 1000).put("messageId", 27).put("type", "inbox")
                .put("isRead", false).put("body", "private OTP 617283").put("address", "617283")
                .put("addressSuffix", "7283").put("contactName", "private").put("otpRedacted", true));
        JSONObject result = data.query(request());
        check(!result.getBoolean("partial") && result.isNull("nextOffset") && result.getInt("limit") == 20, "Defaults");
        check(!data.requests.contains("sms:0") && !result.getJSONObject("sources").has("sms"), "SMS never accessed by default");
        check(result.getJSONObject("sources").getJSONObject("app_usage").getString("coverage").equals("lower_bound"), "Usage coverage");
        JSONArray items = result.getJSONArray("items");
        String[] expected = {"app_session", "photo_added", "file_added", "call", "screenshot", "video_added"};
        check(items.length() == expected.length, "Collapse duplicate sessions and shared Downloads IDs");
        for (int i = 0; i < expected.length; i++)
            check(expected[i].equals(items.getJSONObject(i).getString("type")), "Latest first, stable ties " + i);
        check(items.getJSONObject(0).getLong("durationMs") == 2000 && items.getJSONObject(0).getLong("timeMs") == 7000, "Clipped session");
        check(items.getJSONObject(2).getLong("resourceId") == 26 && items.getJSONObject(2).getLong("timeMs") == 7000
                && items.getJSONObject(2).getString("timeBasis").equals("dateAddedMs"), "Addition, not modification or capture");
        check(items.getJSONObject(5).getLong("durationMs") == 3500 && items.getJSONObject(5).getLong("resourceId") == 27,
                "Distinct image and video with identical MediaStore ID");

        JSONObject messages = data.query(request("sms", "call"));
        String json = messages.toString();
        JSONObject sms = messages.getJSONArray("items").getJSONObject(1);
        check(sms.getLong("timeMs") == 1000 && !sms.getBoolean("isRead") && sms.getString("smsType").equals("inbox"), "Inclusive from");
        check(!json.contains("private") && !json.contains("7283") && !json.contains("otp") && sms.length() == 6, "No identity, OTP or body");
        check(data.query(request("sms", "call").put("query", "617283")).getJSONArray("items").length() == 0, "No private search oracle");
        check(data.query(request("file_added", "photo_added").put("query", "DOWNLOADS")).getJSONArray("items").length() == 2,
                "Filter before de-duplication");
        check(data.query(request("screenshot").put("query", " hOLidAY ")).getJSONArray("items").length() == 1, "Album search");
        JSONObject app = ActivityHistoryStore.query(request().put("packageName", "org.example.reader").put("query", "reaD"),
                (name, from, to, limit, offset, pkg) -> {
                    check(name.equals("app_usage") && "org.example.reader".equals(pkg), "Only the selected package");
                    return data.page(name, from, to, limit, offset, pkg);
                });
        check(app.getJSONArray("items").length() == 1, "App label search");
    }

    private static void pagination() throws Exception {
        Fixture data = new Fixture();
        for (int i = 102; i >= 1; i--) {
            JSONObject image = media(i, 6000, i == 2 ? "needle.png" : "a.png", "Download/");
            data.add("photos", image);
            data.add("files", image);
        }
        data.add("calls", call(6, 5000));
        JSONObject first = data.query(request().put("limit", 1));
        check(first.getInt("nextOffset") == 1 && data.requests.size() == 4, "Read only one source page each");
        JSONObject mid = data.query(request().put("offset", 49).put("limit", 2));
        check(mid.getInt("nextOffset") == 51 && mid.getJSONArray("items").getJSONObject(1).getLong("resourceId") == 52,
                "Merge across source page boundary");
        JSONObject last = data.query(request().put("offset", 101).put("limit", 2));
        check(last.isNull("nextOffset") && !last.getBoolean("partial")
                && last.getJSONArray("items").getJSONObject(1).getString("type").equals("call"), "Exact last page after duplicates");
        JSONObject found = data.query(request("photo_added").put("query", "needle"));
        check(found.getJSONArray("items").getJSONObject(0).getLong("resourceId") == 2, "Query beyond 100 nonmatches");
        check(data.query(request("call").put("offset", Integer.MAX_VALUE)).getJSONArray("items").length() == 0, "Huge offset");

        Fixture busy = new Fixture();
        for (int i = 1001; i >= 1; i--) busy.add("calls", call(i, 2000 + i));
        busy.add("photos", media(4, 1000, "old.png", "Pictures/"));
        JSONObject partial = busy.query(request("call", "photo_added").put("offset", 999));
        check(partial.getBoolean("partial") && partial.isNull("nextOffset") && status(partial, "calls").equals("scan_limit")
                && partial.getJSONArray("items").length() == 1 && busy.requests.size() == 21, "Stop at last proven position");
    }

    private static void failures() throws Exception {
        Fixture data = new Fixture();
        data.add("calls", call(2, 6000));
        JSONObject partial = ActivityHistoryStore.query(request("call", "sms"), (name, from, to, limit, offset, pkg) -> {
            if (name.equals("sms")) throw new IllegalStateException("private SMS detail");
            return data.page(name, from, to, limit, offset, pkg);
        });
        check(partial.getBoolean("partial") && status(partial, "sms").equals("unavailable") && status(partial, "calls").equals("ok")
                && partial.getJSONArray("items").length() == 1 && !partial.toString().contains("private"), "Isolate and sanitize source failure");

        for (Exception error : List.of(new SecurityException("APP_NOT_ALLOWED"), new SecurityException("USAGE_CURRENT_USER_ONLY"),
                new IllegalStateException("USAGE_USER_LOCKED"), new IllegalStateException("OPERATION_CANCELLED"), new InterruptedException())) {
            try {
                ActivityHistoryStore.query(request(), (name, from, to, limit, offset, pkg) -> { throw error; });
                throw new AssertionError("Expected " + error);
            } catch (Exception actual) { check(error == actual, "Propagate access and cancellation errors"); }
        }
        for (JSONObject broken : List.of(new JSONObject().put("items", new JSONArray()).put("nextOffset", 0),
                new JSONObject().put("items", new JSONArray().put(call(1, 2000))).put("nextOffset", 1.5),
                new JSONObject().put("items", new JSONArray().put(call(1, 2000))).put("nextOffset", 2),
                new JSONObject().put("items", new JSONArray().put(call(1, 9000))).put("nextOffset", JSONObject.NULL),
                new JSONObject().put("items", new JSONArray().put(call(1, 2000)).put(call(2, 3000))).put("nextOffset", JSONObject.NULL),
                new JSONObject().put("items", new JSONArray()).put("total", 1).put("nextOffset", JSONObject.NULL))) {
            JSONObject result = ActivityHistoryStore.query(request("call"), (name, from, to, limit, offset, pkg) -> broken);
            check(result.getBoolean("partial") && result.getJSONArray("items").length() == 0, "Reject malformed pages");
        }

        for (int i = 51; i >= 1; i--) data.add("photos", media(i, 7000, "a.png", "Pictures/"));
        JSONObject changed = ActivityHistoryStore.query(request("photo_added", "call").put("limit", 50),
                (name, from, to, limit, offset, pkg) -> {
                    if (offset == 50) data.add("photos", media(93, 5000, "b.png", "Pictures/"));
                    return data.page(name, from, to, limit, offset, pkg);
                });
        check(changed.getBoolean("partial") && changed.isNull("nextOffset") && status(changed, "photos").equals("unavailable")
                && changed.getJSONArray("items").length() == 50, "Changing total stops pagination at the boundary");
        try {
            ActivityHistoryStore.query(request("photo_added").put("limit", 50), (name, from, to, limit, offset, pkg) -> {
                if (offset == 50) throw new SecurityException("USER_CHANGED");
                return data.page(name, from, to, limit, offset, pkg);
            });
            throw new AssertionError("Expected user switch to discard the entire page");
        } catch (SecurityException denied) { check("USER_CHANGED".equals(denied.getMessage()), "Access revoked during pagination"); }
    }

    private static void invalid(String code, JSONObject input) throws Exception {
        try {
            ActivityHistoryStore.query(input, (name, from, to, limit, offset, pkg) -> { throw new AssertionError("Unexpected read"); });
            throw new AssertionError("Expected " + code);
        } catch (IllegalArgumentException invalid) { check(code.equals(invalid.getMessage()), invalid.toString()); }
    }

    private static void validation() throws Exception {
        Fixture empty = new Fixture();
        for (String preset : List.of("today", "yesterday", "last_7_days")) {
            JSONObject result = empty.query(new JSONObject().put("preset", preset));
            long to = result.getLong("to");
            var expected = NativeAppAccess.resolveTimeWindow(new JSONObject().put("preset", preset), ZoneId.systemDefault(), to - 1, "today");
            check(to <= System.currentTimeMillis() && (preset.equals("yesterday") ? expected.to() == result.getLong("from")
                    : result.getLong("from") == expected.from()), "Local day and no future usage query");
        }
        long maxSpan = 31L * 86_400_000;
        empty.query(request().put("to", 1000 + maxSpan).put("limit", 50));
        for (JSONObject input : List.of(request().put("from", 0), request().put("to", 1000), request().put("from", "2000"),
                request().put("to", 1001 + maxSpan), request().put("preset", "today"), new JSONObject().put("to", 5),
                new JSONObject().put("from", System.currentTimeMillis()).put("to", System.currentTimeMillis() + 90000)))
            invalid("INVALID_TIME_RANGE", input);
        invalid("INVALID_PRESET", new JSONObject().put("preset", "week"));
        for (Object value : List.of(0, -1, 51, "20", 1.5, JSONObject.NULL)) invalid("INVALID_LIMIT", request().put("limit", value));
        invalid("INVALID_OFFSET", request().put("offset", -1));
        for (Object value : List.of("sms", new JSONArray(), new JSONArray().put("all"), new JSONArray().put(7)))
            invalid("INVALID_ACTIVITY_TYPES", request().put("types", value));
        invalid("INVALID_ACTIVITY_TYPES", request("app_session", "sms").put("packageName", "org.example"));
        for (Object value : List.of("android", "x..y", "org.example ", 5)) invalid("INVALID_APP_PACKAGE", request().put("packageName", value));
        for (Object value : List.of("a".repeat(257), 5, "\0")) invalid("INVALID_QUERY", request().put("query", value));
        invalid("INVALID_ARGUMENT", request().put("includeRawNumber", true));
    }

    // Use the native session reducer and snapshot here, including its permission recheck.
    private static void sessionIntegration() throws Exception {
        class Usage implements AppUsageSessions.Source {
            int scans;
            long revision = 1;
            public AppBudgetAccess access() { return new AppBudgetAccess(revision, Set.of("org.private.app")); }
            public String label(String pkg) { return "App"; }
            public void scan(long from, long to, AppUsageSessionsLogic logic) {
                scans++;
                logic.accept(500, Kind.RESUME, "org.example.app", "Main");
                logic.accept(2500, Kind.RESUME, "org.private.app", "Hidden");
                logic.accept(3000, Kind.RESUME, "org.example.app", "Main");
                logic.accept(6000, Kind.LOCK, null, null);
            }
        }
        Usage usage = new Usage();
        var snapshot = AppUsageSessions.snapshot(usage, request());
        ActivityHistoryStore.Source source = (name, from, to, limit, offset, pkg) -> switch (name) {
            case "app_usage" -> snapshot.page(limit, offset);
            case "calls" -> new JSONObject().put("items", new JSONArray().put(call(10, 2600))).put("nextOffset", JSONObject.NULL);
            default -> throw new AssertionError("unexpected source");
        };
        JSONObject page = ActivityHistoryStore.query(request("app_session", "call"), source);
        JSONArray items = page.getJSONArray("items");
        check(!page.getBoolean("partial") && items.length() == 3 && usage.scans == 1, "One usage scan for timeline");
        check(items.getJSONObject(0).getLong("endMs") == 6000 && items.getJSONObject(0).getLong("durationMs") == 3000,
                "Lock closes session");
        check(items.getJSONObject(1).getLong("resourceId") == 10, "Call between sessions");
        check(items.getJSONObject(2).getLong("startMs") == 1000 && items.getJSONObject(2).getLong("endMs") == 2500,
                "Clip left boundary and stop at hidden app");
        check(!page.toString().contains("org.private.app"), "No blocked package");
        usage.revision++;
        try {
            ActivityHistoryStore.query(request("app_session", "call"), source);
            throw new AssertionError("policy change leaked pending data");
        } catch (SecurityException denied) {
            check("APP_NOT_ALLOWED".equals(denied.getMessage()), "Revocation must fail closed");
        }
    }

    private static void recordings() throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 1; i <= 52; i++) {
            rows.add(new JSONObject().put("id", i).put("displayName", "memo" + i)
                    .put("isTrashed", i == 52).put("dateAddedMs", i * 100L)
                    .put("durationMs", 1000).put("dateModifiedMs", 10000 - i));
        }
        var sorted = RecordingAdditions.read((limit, offset) -> new JSONObject()
                .put("total", 52).put("nextOffset", offset == 0 ? 50 : JSONObject.NULL)
                .put("items", new JSONArray(rows.subList(offset, Math.min(52, offset + limit)))), 4900, 5300);
        check(sorted.size() == 3 && sorted.get(0).getLong("id") == 51, "Read past modified-order page and exclude trash");
        Fixture data = new Fixture();
        sorted.forEach(row -> data.add("recorder", row));
        JSONObject page = data.query(request("recording_added"));
        JSONObject first = page.getJSONArray("items").getJSONObject(0);
        check(first.getLong("resourceId") == 51 && first.getLong("timeMs") == 5100 && first.getLong("durationMs") == 1000,
                "Optional recording metadata");
        check(!data.query(request()).getJSONObject("sources").has("recorder"), "No implicit recorder lookup");
        JSONObject absent = ActivityHistoryStore.query(request("recording_added"), (name, from, to, limit, offset, pkg) -> {
            throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
        });
        check(absent.getBoolean("partial") && status(absent,"recorder").equals("unavailable"), "Missing recorder is explicit");
        try {
            RecordingAdditions.read((limit, offset) -> new JSONObject().put("total", 1001), 1, 9000);
            throw new AssertionError("Oversized recordings library");
        } catch (IllegalStateException limited) {
            check("RECORDING_SCAN_LIMIT".equals(limited.getMessage()), "Bound before collecting recording rows");
        }
    }

    private static void taskMarkers() throws Exception {
        var root = java.nio.file.Files.createTempDirectory("timeline-tasks");
        try {
            for (String id : List.of("1","2","3","4","5","x")) {
                var d = java.nio.file.Files.createDirectory(root.resolve(id));
                if (id.equals("3")) java.nio.file.Files.createSymbolicLink(d.resolve("done"),root.resolve("1/done"));
                else java.nio.file.Files.writeString(d.resolve("done"),id.equals("2") ? "failed" : "completed");
            }
            var rows = new ArrayList<JSONObject>();
            var seen = new java.util.HashSet<>(Set.of("5"));
            HistoryRecords.taskMarkers(root.toFile(),1,Long.MAX_VALUE,rows,seen);
            HistoryRecords.taskMarkers(root.toFile(),1,Long.MAX_VALUE,rows,seen);
            check(rows.size()==2, "Only distinct completed task markers are visible");
            for (var row : rows) check(row.length()==2 && Set.of("1","4").contains(row.getString("id")),
                    "Task ID and timestamp only");
        } finally {
            try (var paths = java.nio.file.Files.walk(root)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
                    java.nio.file.Files.delete(path);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        taskMarkers();
        String privateUrl = "https://example.org/private?token=hidden";
        var bookmark = new JSONObject().put("bookmarkId","1").put("url",privateUrl).put("title",privateUrl);
        JSONObject projected = HistoryRecords.browserEntry(bookmark,false,1234);
        check(projected.getString("domain").equals("example.org") && projected.getString("title").isEmpty()
                && !projected.toString().contains("hidden"), "Surf fallback URL is private");
        Fixture events = new Fixture();
        events.add("visits", new JSONObject().put("id","v").put("timeMs",1000).put("placeId","p")
                .put("startMs",300).put("lastMs",3000).put("endMs",JSONObject.NULL).put("state","incomplete")
                .put("durationMs",2000).put("label","Library").put("labelSource","user").put("lat","private"));
        events.add("notebook", new JSONObject().put("id","n").put("kind","knowledge").put("title","Check")
                .put("timeMs",1500).put("summary","private"));
        events.add("bookmarks", new JSONObject().put("id","b").put("timeMs",1700).put("title","Guide")
                .put("domain","example.com").put("url","private"));
        events.add("tasks", new JSONObject().put("id","42").put("timeMs",1600).put("prompt","private"));
        JSONObject merged = events.query(request("visit","note_saved","bookmark_added","task_completed"));
        JSONArray rows = merged.getJSONArray("items");
        check(!merged.getBoolean("partial") && rows.length()==4, "Explicit cross-source query");
        check(!merged.toString().contains("private"),"No precise location, note text, URL or task prompt");
        check(rows.getJSONObject(0).getString("domain").equals("example.com"),"Bookmark first");
        check(rows.getJSONObject(3).isNull("endMs"),"Unknown departure stays unknown");
        JSONObject coarse = ActivityHistoryStore.query(request("visit"),
                (name,from,to,limit,offset,pkg) -> {
                    JSONObject page = events.page(name,from,to,limit,offset,pkg);
                    JSONObject visit = new JSONObject(page.getJSONArray("items").getJSONObject(0).toString());
                    return page.put("items",new JSONArray().put(visit.put("approximate",true))).put("partial",true);
                });
        check(coarse.getBoolean("partial") && coarse.getJSONArray("items").getJSONObject(0).getBoolean("approximate"),
                "Preserve coarse visit qualifier in timeline");
        JSONObject noFix = ActivityHistoryStore.query(request("visit"),
                (name,from,to,limit,offset,pkg) -> new JSONObject().put("items",new JSONArray())
                        .put("nextOffset",JSONObject.NULL).put("partial",true));
        check(noFix.getBoolean("partial") && noFix.getJSONArray("items").length()==0
                && noFix.getJSONObject("sources").getJSONObject("visits").getString("status").equals("partial"),
                "No reliable fix is not a complete empty history");
        JSONObject subset = ActivityHistoryStore.query(request("task_completed"),
                (name,from,to,limit,offset,pkg) -> events.page(name,from,to,limit,offset,pkg).put("partial",true));
        check(subset.getBoolean("partial") && subset.getJSONArray("items").length()==1
                && subset.isNull("nextOffset"),"Keep visible tasks when only one task store is readable");
        check(events.query(request("visit").put("query","LIBRA")).getJSONArray("items").length()==1,"Place filter");
        check(events.query(request()).getJSONArray("items").length()==0,"Explicit sources stay private by default");
        recordings();
        sessionIntegration();
        validation();
        mixed();
        pagination();
        failures();
        System.out.println("ActivityHistoryStoreTest: " + checks + " checks passed");
    }
}
