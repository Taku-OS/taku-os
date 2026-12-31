package org.agentos.assistant;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercise production ActivityHistorySources + PhotosStore.Additions against counting resolver doubles. */
public final class ActivityHistorySourcesTest {
    private static int checks;

    private static void check(boolean value, String reason) {
        checks++;
        if (!value) throw new AssertionError(reason);
    }

    private static final class CountingResolver extends ContentResolver {
        final List<Object[]> images = new ArrayList<>(), videos = new ArrayList<>();
        final List<long[]> calls = new ArrayList<>(), sms = new ArrayList<>();
        int photoQueries, photoRowsRead, callQueries, callRowsRead, smsQueries, smsRowsRead;
        int totalQueries, closed;
        int interruptAtRow = -1;

        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            totalQueries++;
            photoQueries++;
            Set<String> allowed = Set.of("_id", "_display_name", "datetaken", "date_added", "relative_path", "mime_type",
                    "_size", "bucket_display_name", "width", "height", "duration", "is_favorite", "is_trashed", "is_pending",
                    "volume_name", "generation_modified");
            for (String col : columns) check(allowed.contains(col), "Public photo projection only: " + col);
            boolean video = uri.toString().contains("/video/");
            String selection = args.getString(QUERY_ARG_SQL_SELECTION);
            check(selection.contains("is_pending=0") && selection.contains("is_trashed=0"), "Published non-trash media only");
            String[] params = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            long fromSec = Long.parseLong(params[0]), toSec = Long.parseLong(params[1]);
            List<Object[]> rows = new ArrayList<>();
            for (Object[] row : video ? videos : images) {
                if ((int) row[11] != 0 || (int) row[12] != 0) continue;
                long addedSec = ((Number) row[9]).longValue();
                if (addedSec < fromSec || addedSec >= toSec) continue;
                rows.add(row);
            }
            rows.sort(Comparator.comparingLong((Object[] r) -> ((Number) r[9]).longValue())
                    .thenComparingLong(r -> ((Number) r[0]).longValue()).reversed());
            int offset = args.getInt(QUERY_ARG_OFFSET), limit = args.getInt(QUERY_ARG_LIMIT);
            check(limit > 0 && limit <= 128, "Bounded MediaStore batch");
            int[] at = {offset - 1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class}, (p, m, v) -> switch (m.getName()) {
                case "moveToNext" -> {
                    boolean next = ++at[0] < rows.size() && at[0] < offset + limit;
                    if (next) {
                        photoRowsRead++;
                        if (interruptAtRow > 0 && photoRowsRead == interruptAtRow) Thread.currentThread().interrupt();
                    }
                    yield next;
                }
                case "isNull" -> rows.get(at[0])[(int) v[0]] == null;
                case "getString" -> rows.get(at[0])[(int) v[0]];
                case "getLong" -> ((Number) rows.get(at[0])[(int) v[0]]).longValue();
                case "getInt" -> ((Number) rows.get(at[0])[(int) v[0]]).intValue();
                case "close" -> { closed++; yield null; }
                default -> throw new AssertionError("Unexpected photo cursor method " + m.getName());
            });
        }

        @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String sortOrder) {
            totalQueries++;
            boolean isSms = uri.toString().equals("content://sms");
            Set<String> allowed = isSms
                    ? Set.of("_id", "date", "type", "read")
                    : Set.of("_id", "date", "type", "is_read", "duration");
            for (String col : columns) check(allowed.contains(col), "Metadata-only comm projection: " + col);
            check("date DESC, _id DESC".equals(sortOrder), "Deterministic sort order");
            if (isSms) {
                smsQueries++;
                check(selection.contains("type IN (1,2)"), "Inbox/sent filter");
            } else {
                callQueries++;
            }
            long from = Long.parseLong(args[0]), to = Long.parseLong(args[1]);
            List<long[]> rows = new ArrayList<>();
            for (long[] row : isSms ? sms : calls) {
                if (row[1] < from || row[1] >= to) continue;
                if (isSms && row[2] != 1 && row[2] != 2) continue;
                rows.add(row);
            }
            rows.sort(Comparator.comparingLong((long[] r) -> r[1]).thenComparingLong(r -> r[0]).reversed());
            int[] at = {-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class}, (p, m, v) -> switch (m.getName()) {
                case "moveToNext" -> {
                    boolean next = ++at[0] < rows.size();
                    if (next) {
                        int count = isSms ? ++smsRowsRead : ++callRowsRead;
                        if (interruptAtRow > 0 && count == interruptAtRow) Thread.currentThread().interrupt();
                    }
                    yield next;
                }
                case "getLong" -> rows.get(at[0])[(int) v[0]];
                case "getInt" -> (int) rows.get(at[0])[(int) v[0]];
                case "close" -> { closed++; yield null; }
                default -> throw new AssertionError("Unexpected comm cursor method " + m.getName());
            });
        }
    }

    private static Object[] photoRow(long id, boolean video, long dateAddedSec, String name, String relPath) {
        return new Object[]{id, name, "Camera", relPath, video ? "video/mp4" : "image/png", 512L,
                100, 200, 0L, dateAddedSec, 0, 0, 0, "external_primary", 1L, 4000L};
    }

    private static JSONObject req(long from, long to, String... types) throws Exception {
        return new JSONObject().put("from", from).put("to", to).put("types", new JSONArray(List.of(types)));
    }

    private static String status(JSONObject result, String source) throws Exception {
        return result.getJSONObject("sources").getJSONObject(source).getString("status");
    }

    private static void photosLinearScan() throws Exception {
        // 200-image baseline
        CountingResolver small = new CountingResolver();
        for (int i = 1; i <= 200; i++) small.images.add(photoRow(i, false, 100L + i, "img-" + i + ".png", "DCIM/Camera/"));
        JSONObject smallRes = ActivityHistoryStore.query(
                req(100_000, 1_100_000, "photo_added").put("query", "no_such_item"),
                new ActivityHistorySources(small, () -> {}));
        check(!smallRes.getBoolean("partial") && smallRes.isNull("nextOffset") && smallRes.getJSONArray("items").length() == 0,
                "200-image non-matching query completes");
        check(small.photoRowsRead == 200 && small.photoQueries == 3 && small.closed == small.totalQueries,
                "200-image read is linear: rows=" + small.photoRowsRead + " queries=" + small.photoQueries);

        // 1,000-image non-matching query: must read 1,000 rows in 9 queries (not 10,500 rows / 270 queries)
        CountingResolver thousand = new CountingResolver();
        for (int i = 1; i <= 1000; i++) thousand.images.add(photoRow(i, false, 99L + i, "img-" + i + ".png", "DCIM/Camera/"));
        JSONObject res1000 = ActivityHistoryStore.query(
                req(100_000, 1_100_000, "photo_added").put("query", "no_such_item"),
                new ActivityHistorySources(thousand, () -> {}));
        check(!res1000.getBoolean("partial") && res1000.isNull("nextOffset") && res1000.getJSONArray("items").length() == 0
                && status(res1000, "photos").equals("ok"), "1,000-image non-matching query completes without partial");
        check(thousand.photoRowsRead == 1000 && thousand.photoQueries == 9 && thousand.closed == thousand.totalQueries,
                "1,000-image scan stays O(N): rows=" + thousand.photoRowsRead + " queries=" + thousand.photoQueries);

        // Short limit=1 query only fetches one batch per collection
        CountingResolver shortReq = new CountingResolver();
        for (int i = 1; i <= 1000; i++) shortReq.images.add(photoRow(i, false, 99L + i, "img-" + i + ".png", "DCIM/Camera/"));
        JSONObject top = ActivityHistoryStore.query(
                req(100_000, 1_100_000, "photo_added").put("limit", 1),
                new ActivityHistorySources(shortReq, () -> {}));
        check(top.getJSONArray("items").getJSONObject(0).getLong("resourceId") == 1000 && top.getInt("nextOffset") == 1,
                "Top item returned");
        check(shortReq.photoQueries == 2 && shortReq.photoRowsRead == 128 && shortReq.closed == shortReq.totalQueries,
                "Short query stops after first batch");

        // 1,500 images: hits scan_limit cleanly and does not scan past the cap window
        CountingResolver over = new CountingResolver();
        for (int i = 1; i <= 1500; i++) over.images.add(photoRow(i, false, 100L + i, "img-" + i + ".png", "DCIM/Camera/"));
        JSONObject limited = ActivityHistoryStore.query(
                req(100_000, 2_000_000, "photo_added").put("query", "no_such_item"),
                new ActivityHistorySources(over, () -> {}));
        check(limited.getBoolean("partial") && limited.isNull("nextOffset") && status(limited, "photos").equals("scan_limit"),
                "Over-cap photos report scan_limit");
        check(over.photoRowsRead <= 1024 && over.photoQueries <= 10 && over.closed == over.totalQueries,
                "Over-cap photos bounded: rows=" + over.photoRowsRead + " queries=" + over.photoQueries);

        // Mixed images, screenshots, and videos across a 50-row source page boundary
        CountingResolver mixed = new CountingResolver();
        for (int i = 1; i <= 60; i++) {
            mixed.images.add(photoRow(i, false, 500L, "p-" + i + ".png", i % 2 == 0 ? "Pictures/Screenshots/" : "DCIM/Camera/"));
            mixed.videos.add(photoRow(i, true, 500L, "v-" + i + ".mp4", "DCIM/Camera/"));
        }
        JSONObject boundary = ActivityHistoryStore.query(
                req(499_000, 501_000, "photo_added", "screenshot", "video_added").put("offset", 49).put("limit", 4),
                new ActivityHistorySources(mixed, () -> {}));
        JSONArray items = boundary.getJSONArray("items");
        check(!boundary.getBoolean("partial") && boundary.getInt("nextOffset") == 53 && items.length() == 4,
                "Mixed photo/video paging across boundary");
        // For same dateAdded=500 and same id descending: (60,img),(60,vid),(59,img),(59,vid)...
        // Index 49 is (36,vid), index 50 is (35,img), index 51 is (35,vid), index 52 is (34,img/screenshot)
        check(items.getJSONObject(0).getLong("resourceId") == 36 && items.getJSONObject(0).getString("type").equals("video_added"), "Index 49");
        check(items.getJSONObject(1).getLong("resourceId") == 35 && items.getJSONObject(1).getString("type").equals("photo_added"), "Index 50");
        check(items.getJSONObject(2).getLong("resourceId") == 35 && items.getJSONObject(2).getString("type").equals("video_added"), "Index 51");
        check(items.getJSONObject(3).getLong("resourceId") == 34 && items.getJSONObject(3).getString("type").equals("screenshot"), "Index 52");
        check(mixed.photoQueries == 2 && mixed.closed == mixed.totalQueries, "Mixed page stays single-batch per collection");
    }

    private static void communicationsSingleScanAndMutation() throws Exception {
        // Calls: 60 rows sharing date=500_000 + 60 rows sharing date=400_000
        CountingResolver callsRes = new CountingResolver();
        for (int i = 1; i <= 60; i++) callsRes.calls.add(new long[]{i, 400_000L, 2, 1, 30});
        for (int i = 61; i <= 120; i++) callsRes.calls.add(new long[]{i, 500_000L, 1, 0, 15});

        JSONObject noMatch = ActivityHistoryStore.query(
                req(300_000, 600_000, "call").put("query", "voicemail"),
                new ActivityHistorySources(callsRes, () -> {}));
        check(!noMatch.getBoolean("partial") && noMatch.isNull("nextOffset") && noMatch.getJSONArray("items").length() == 0,
                "Calls non-matching multi-page query completes");
        check(callsRes.callQueries == 1 && callsRes.callRowsRead == 120 && callsRes.closed == callsRes.totalQueries,
                "Calls queried exactly once across all pages: queries=" + callsRes.callQueries);

        // Mid-pagination deletion + same-timestamp stability across page boundary
        CountingResolver callMut = new CountingResolver();
        for (int i = 1; i <= 60; i++) callMut.calls.add(new long[]{i, 400_000L, 2, 1, 30});
        for (int i = 61; i <= 120; i++) callMut.calls.add(new long[]{i, 500_000L, 1, 0, 15});
        int[] callChecks = {0};
        ActivityHistorySources callSource = new ActivityHistorySources(callMut, () -> {
            if (++callChecks[0] == 2) callMut.calls.removeIf(r -> r[0] > 110);
        });
        JSONObject callPage = ActivityHistoryStore.query(
                req(300_000, 600_000, "call").put("offset", 45).put("limit", 20), callSource);
        JSONArray callItems = callPage.getJSONArray("items");
        check(!callPage.getBoolean("partial") && callPage.getInt("nextOffset") == 65 && callItems.length() == 20,
                "Calls cross-page read stable under deletion");
        for (int i = 0; i < 20; i++) {
            long expectedId = 75L - i;
            long expectedTime = expectedId >= 61 ? 500_000L : 400_000L;
            JSONObject item = callItems.getJSONObject(i);
            check(item.getLong("resourceId") == expectedId && item.getLong("timeMs") == expectedTime,
                    "No skipped/shifted call at index " + i + ": got " + item.getLong("resourceId"));
        }
        check(callMut.callQueries == 1 && callChecks[0] == 2 && callMut.closed == callMut.totalQueries,
                "Single DB query + profile rechecked on second page");

        // Calls scan_limit cap at SCAN_LIMIT + 1
        CountingResolver manyCalls = new CountingResolver();
        for (int i = 1; i <= 1200; i++) manyCalls.calls.add(new long[]{i, 300_000L + i, 1, 1, 10});
        JSONObject callLimited = ActivityHistoryStore.query(
                req(300_000, 400_000, "call").put("query", "voicemail"),
                new ActivityHistorySources(manyCalls, () -> {}));
        check(callLimited.getBoolean("partial") && callLimited.isNull("nextOffset")
                && status(callLimited, "calls").equals("scan_limit"), "Calls scan_limit reported");
        check(manyCalls.callQueries == 1 && manyCalls.callRowsRead == ActivityHistoryStore.SCAN_LIMIT + 1
                && manyCalls.closed == manyCalls.totalQueries,
                "Calls capped at SCAN_LIMIT+1 in one query: rows=" + manyCalls.callRowsRead);

        // SMS: same-timestamp ties, draft excluded, mid-pagination deletion, single query, and scan_limit
        CountingResolver smsMut = new CountingResolver();
        for (int i = 1; i <= 60; i++) smsMut.sms.add(new long[]{i, 400_000L, 2, 1});
        for (int i = 61; i <= 120; i++) smsMut.sms.add(new long[]{i, 500_000L, 1, 0});
        smsMut.sms.add(new long[]{999, 550_000L, 3, 0}); // draft must be excluded
        int[] smsChecks = {0};
        ActivityHistorySources smsSource = new ActivityHistorySources(smsMut, () -> {
            if (++smsChecks[0] == 2) smsMut.sms.removeIf(r -> r[0] > 110);
        });
        JSONObject smsPage = ActivityHistoryStore.query(
                req(300_000, 600_000, "sms").put("offset", 45).put("limit", 20), smsSource);
        JSONArray smsItems = smsPage.getJSONArray("items");
        check(!smsPage.getBoolean("partial") && smsPage.getInt("nextOffset") == 65 && smsItems.length() == 20,
                "SMS cross-page read stable under deletion");
        for (int i = 0; i < 20; i++) {
            long expectedId = 75L - i;
            JSONObject item = smsItems.getJSONObject(i);
            check(item.getLong("resourceId") == expectedId
                    && item.getString("smsType").equals(expectedId >= 61 ? "inbox" : "sent"),
                    "No skipped/shifted SMS at index " + i);
        }
        check(smsMut.smsQueries == 1 && smsChecks[0] == 2 && smsMut.closed == smsMut.totalQueries,
                "SMS single query + closed cursor");

        CountingResolver manySms = new CountingResolver();
        for (int i = 1; i <= 1200; i++) manySms.sms.add(new long[]{i, 300_000L + i, 1, 1});
        JSONObject smsLimited = ActivityHistoryStore.query(
                req(300_000, 400_000, "sms").put("query", "sent"),
                new ActivityHistorySources(manySms, () -> {}));
        check(smsLimited.getBoolean("partial") && smsLimited.isNull("nextOffset")
                && status(smsLimited, "sms").equals("scan_limit"), "SMS scan_limit reported");
        check(manySms.smsQueries == 1 && manySms.smsRowsRead == ActivityHistoryStore.SCAN_LIMIT + 1
                && manySms.closed == manySms.totalQueries,
                "SMS capped at SCAN_LIMIT+1 in one query");
    }

    private static void cancellationAndProfileRecheck() throws Exception {
        CountingResolver cancelledCalls = new CountingResolver();
        for (int i = 1; i <= 200; i++) cancelledCalls.calls.add(new long[]{i, 300_000L + i, 1, 1, 5});
        cancelledCalls.interruptAtRow = 10;
        try {
            ActivityHistoryStore.query(req(300_000, 400_000, "call"), new ActivityHistorySources(cancelledCalls, () -> {}));
            throw new AssertionError("Expected InterruptedException");
        } catch (InterruptedException expected) {
            check(cancelledCalls.callRowsRead == 10 && cancelledCalls.closed == cancelledCalls.totalQueries,
                    "Call cursor closed and aborted on interrupt");
        } finally {
            Thread.interrupted();
        }

        CountingResolver cancelledPhotos = new CountingResolver();
        for (int i = 1; i <= 200; i++) cancelledPhotos.images.add(photoRow(i, false, 100L + i, "img.png", "DCIM/Camera/"));
        cancelledPhotos.interruptAtRow = 10;
        try {
            ActivityHistoryStore.query(req(100_000, 500_000, "photo_added"), new ActivityHistorySources(cancelledPhotos, () -> {}));
            throw new AssertionError("Expected OPERATION_CANCELLED");
        } catch (IllegalStateException expected) {
            check("OPERATION_CANCELLED".equals(expected.getMessage())
                    && cancelledPhotos.photoRowsRead == 10 && cancelledPhotos.closed == cancelledPhotos.totalQueries,
                    "Photo cursor closed and aborted on interrupt");
        } finally {
            Thread.interrupted();
        }

        CountingResolver recheck = new CountingResolver();
        for (int i = 1; i <= 80; i++) recheck.calls.add(new long[]{i, 300_000L + i, 1, 1, 5});
        int[] count = {0};
        try {
            ActivityHistoryStore.query(req(300_000, 400_000, "call").put("offset", 50).put("limit", 10),
                    new ActivityHistorySources(recheck, () -> {
                        if (++count[0] == 2) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
                    }));
            throw new AssertionError("Expected profile recheck failure");
        } catch (SecurityException expected) {
            check("USAGE_CURRENT_USER_ONLY".equals(expected.getMessage()), "Profile rechecked on cached page");
        }
    }

    public static void main(String[] args) throws Exception {
        photosLinearScan();
        communicationsSingleScanAndMutation();
        cancellationAndProfileRecheck();
        System.out.println("ActivityHistorySourcesTest: " + checks + " checks passed");
    }
}
