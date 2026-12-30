package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Exercise the production store against a narrow MediaProvider boundary, without a device. */
public final class PhotosStoreTest {
    private static int checks;
    private static synchronized void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(code.equals(expected.getMessage()), expected.toString());
        }
    }

    private static final class Resolver extends ContentResolver {
        final List<Object[]> images = new ArrayList<>(), videos = new ArrayList<>();
        final List<Bundle> queries = new ArrayList<>();
        ContentValues lastUpdate;
        Uri lastUri;
        boolean moveDuringUpdate, denied, nullCursor, ignoreWrite, wrongAlbum, wrongPath, wrongMoveSize, missingMove;
        int updated = 1, closed;
        boolean nullInsert, nullOutput, failOutput, incorrectSize;
        int deletes, materialized, albumRows;
        byte[] savedBytes;
        CountDownLatch copying, release;

        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            if (denied) throw new SecurityException("sensitive filename must not escape");
            if (nullCursor) return null;
            queries.add(args);
            Set<String> allowed = Set.of("_id", "_display_name", "datetaken", "date_added", "relative_path", "mime_type",
                    "_size", "bucket_display_name", "width", "height", "duration", "is_favorite", "is_trashed", "is_pending", "volume_name", "generation_modified");
            for (String column : columns) check(allowed.contains(column), "Public projection only: " + column);
            boolean video = uri.toString().contains("/video/");
            if (columns.length > 4) check(video == List.of(columns).contains("duration"), "Duration only for Video collection");
            String selection = args.getString(QUERY_ARG_SQL_SELECTION);
            check(selection.contains("is_pending=0"), "Published items only");
            String[] parameters = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            List<Object[]> rows = new ArrayList<>();
            for (Object[] row : video ? videos : images) {
                // Emulate MediaProvider's implicit trash filter even when SQL asks for trash.
                if ((int) row[11] == 1 && args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) != MediaStore.MATCH_INCLUDE) continue;
                if ((int) row[12] != 0) continue;
                if (selection.contains("is_trashed=0") && (int) row[11] != 0) continue;
                if (selection.contains("_id=?") && ((Number) row[0]).longValue() != Long.parseLong(parameters[0])) continue;
                boolean fallback = ((Number) row[8]).longValue() <= 0;
                if (selection.contains("datetaken>0") && fallback || selection.contains("datetaken<=0") && !fallback) continue;
                if (selection.contains("is_favorite=1") && (int) row[10] != 1) continue;
                int param = 0;
                if (selection.contains("bucket_display_name=?") && !row[2].equals(parameters[param++])) continue;
                if (selection.contains(">=?")) {
                    long date = ((Number) row[selection.contains("date_added>=?") ? 9 : 8]).longValue();
                    if (date < Long.parseLong(parameters[param]) || date >= Long.parseLong(parameters[param+1])) continue;
                }
                rows.add(row);
            }
            String sort = args.getString(QUERY_ARG_SQL_SORT_ORDER);
            if (sort != null) {
                int key = sort.startsWith("date_added") ? 9 : sort.startsWith("datetaken") ? 8 : 0;
                rows.sort(java.util.Comparator.comparingLong((Object[] r) -> (Long) r[key]).thenComparingLong(r -> (Long) r[0]).reversed());
            }
            int offset = args.getInt(QUERY_ARG_OFFSET), limit = args.getInt(QUERY_ARG_LIMIT);
            if (limit > 0) check(limit <= 128, "MediaStore pages bounded");
            if (columns.length != 1 && !selection.contains("_id=?")) check(limit > 0, "Metadata always paged");
            int[] at = {offset - 1};
            int[] mapping = columns.length == 4 ? new int[]{2,3,8,9} : java.util.stream.IntStream.range(0,columns.length).toArray();
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class}, (proxy, method, values) -> switch (method.getName()) {
                case "getCount" -> { check(columns.length == 1, "Only narrow count cursor is unbounded"); yield rows.size(); }
                case "moveToNext" -> {
                    boolean advanced = ++at[0] < rows.size() && (limit == 0 || at[0] < offset + limit);
                    if (advanced) {
                        if (columns.length == 4) albumRows++;
                        else materialized++;
                    }
                    yield advanced;
                }
                case "isNull" -> rows.get(at[0])[mapping[(int) values[0]]] == null;
                case "getString" -> rows.get(at[0])[mapping[(int) values[0]]];
                case "getLong" -> ((Number) rows.get(at[0])[mapping[(int) values[0]]]).longValue();
                case "getInt" -> ((Number) rows.get(at[0])[mapping[(int) values[0]]]).intValue();
                case "close" -> { closed++; yield null; }
                default -> throw new AssertionError("Unexpected cursor method " + method.getName());
            });
        }

        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            if (denied) throw new SecurityException("private data");
            if (values.containsKey("relative_path")) {
                check(selection.equals("volume_name=? AND _id=? AND generation_modified=? AND is_pending=0 AND is_trashed=0"),
                        "Conditional published revision update");
                check(uri.toString().startsWith("content://media/" + args[0] + "/"), "Volume-scoped update");
                for (Object[] row : uri.toString().contains("/video/") ? videos : images) {
                    if (!row[0].toString().equals(args[1])) continue;
                    if (moveDuringUpdate) { row[3] = "DCIM/Elsewhere/"; row[14] = 19L; }
                    if (!row[13].equals(args[0]) || !row[14].toString().equals(args[2])
                            || (int) row[11] != 0 || (int) row[12] != 0) return 0;
                }
            } else check(selection == null && args == null, "Item-scoped update");
            lastUpdate = values; lastUri = uri;
            if (!ignoreWrite && updated == 1) {
                for (Object[] row : uri.toString().contains("/video/") ? videos : images) {
                    if (((Number) row[0]).longValue() != ContentUris.parseId(uri)) continue;
                    if (values.containsKey("relative_path")) {
                        String path = (String) values.get("relative_path");
                        boolean video = uri.toString().contains("/video/");
                        check(video ? path.startsWith("Movies/") || path.startsWith("DCIM/") : path.startsWith("Pictures/") || path.startsWith("DCIM/"), "MediaProvider type-specific roots");
                        row[3] = wrongPath ? "DCIM/Wrong/" : path;
                        row[2] = wrongAlbum ? "Wrong" : path.split("/")[1];
                        if (wrongMoveSize) row[5] = 999L;
                        if (missingMove) row[12] = 1;
                    }
                    if (values.containsKey("is_favorite")) row[10] = values.get("is_favorite");
                    if (values.containsKey("is_trashed")) row[11] = values.get("is_trashed");
                    if (values.containsKey("is_pending")) row[12] = values.get("is_pending");
                }
            }
            return updated;
        }

        @Override public Uri insert(Uri uri, ContentValues values) {
            if (nullInsert) return null;
            check(uri.toString().endsWith("/images/media"), "Save into Images");
            check(values.get("is_pending").equals(1), "Save starts pending");
            Object[] row = row(100, false, 0, 1);
            row[1] = values.get("_display_name"); row[2] = "Taku";
            row[3] = values.get("relative_path") + "/"; row[4] = values.get("mime_type");
            images.add(row);
            return ContentUris.withAppendedId(uri, 100);
        }

        @Override public OutputStream openOutputStream(Uri uri) {
            if (nullOutput) return null;
            check(images.stream().anyMatch(row -> row[0].equals(100L) && row[12].equals(1)), "Byte copy only while pending");
            return new ByteArrayOutputStream() {
                @Override public void write(byte[] data, int off, int len) {
                    if (copying != null) {
                        copying.countDown();
                        try {
                            if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("Other calls stalled");
                        } catch (InterruptedException expected) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    super.write(data, off, len);
                }
                @Override public void close() throws IOException {
                    savedBytes = toByteArray();
                    if (failOutput) throw new IOException("SIMULATED_OUTPUT_FAILURE");
                    for (Object[] row : images) if (row[0].equals(100L)) row[5] = (long) savedBytes.length + (incorrectSize ? 1 : 0);
                }
            };
        }

        @Override public int delete(Uri uri, String selection, String[] args) {
            check(ContentUris.parseId(uri) == 100, "Cleanup deletes only this save, never existing media");
            deletes++;
            images.removeIf(row -> row[0].equals(100L));
            return 1;
        }
    }

    private static Object[] row(long id, boolean video, int trash, int pending) {
        return new Object[]{id, "Trip.jpg", "Camera", "DCIM/Camera/", video ? "video/mp4" : "image/jpeg", 123L,
                100, 200, 0L, 100L, 0, trash, pending, "external_primary", 17L, 3000L};
    }
    private static JSONObject call(Resolver resolver, String method, JSONObject input) throws Exception {
        return PhotosStore.call(new Context(resolver), method, input);
    }

    public static void main(String[] args) throws Exception {
        Resolver timeline = new Resolver();
        Object[] imported = row(7, false, 0, 0);
        imported[8] = 1_000L; // taken long before import
        imported[9] = 102L;
        timeline.images.add(imported);
        timeline.images.add(row(8, false, 0, 0));
        timeline.images.add(row(10, false, 1, 0));
        timeline.videos.add(row(9, true, 0, 0));
        JSONObject page = PhotosStore.additions(timeline, 99_001, 102_001, 2, 0);
        check(page.getInt("total") == 3 && page.getInt("nextOffset") == 2, "Added-time pagination");
        check(page.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 7
                && page.getJSONArray("items").getJSONObject(1).getLong("mediaId") == 9, "Merge by added time and ID");
        check(PhotosStore.additions(timeline, 100_001, 102_000, 2, 0).getInt("total") == 0,
                "Half-open addition window at sub-second bounds");
        PhotosStore.Additions stream = PhotosStore.additions(timeline, 99_001, 102_001);
        JSONObject firstStream = stream.page(2, 0);
        check(firstStream.getInt("nextOffset") == 2 && firstStream.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 7
                && firstStream.getJSONArray("items").getJSONObject(1).getLong("mediaId") == 9, "Stateful additions first page");
        int queriesAfterFirst = timeline.queries.size();
        JSONObject secondStream = stream.page(2, 2);
        check(secondStream.isNull("nextOffset") && secondStream.getJSONArray("items").length() == 1
                && secondStream.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 8
                && timeline.queries.size() == queriesAfterFirst, "Stateful additions reuses buffered runs without re-reading");
        check(call(timeline, "media/list", new JSONObject().put("from", 100_001).put("to", 102_001))
                .getInt("total") == 0, "Default media search keeps capture-time semantics");
        Resolver resolver = new Resolver();
        resolver.images.add(row(1, false, 0, 0)); resolver.images.add(row(2, false, 1, 0));
        resolver.images.add(row(3, false, 0, 1)); resolver.videos.add(row(4, true, 0, 0));
        JSONObject list = call(resolver, "media/list", new JSONObject());
        check(list.getInt("total") == 2 && list.getInt("limit") == 20 && list.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 4, "Both collections, pending/trash excluded, default pagination");
        check(call(resolver, "media/list", new JSONObject().put("includeTrashed", true)).getInt("total") == 3, "Trash explicitly included");
        check(call(resolver, "albums/list", new JSONObject()).getJSONArray("items").getJSONObject(0).getInt("totalCount") == 2, "Album aggregation uses published non-trash rows");
        JSONObject id = new JSONObject().put("mediaId", 2);
        check(call(resolver, "media/get", id).getBoolean("isTrashed"), "Get includes trash by default");
        fails("PHOTO_NOT_FOUND", () -> call(resolver, "media/get", new JSONObject(id.toString()).put("includeTrashed", false)));
        fails("PHOTO_NOT_FOUND", () -> call(resolver, "media/get", new JSONObject().put("mediaId", 3)));
        resolver.videos.add(row(1, true, 0, 0));
        fails("PHOTO_AMBIGUOUS_ID", () -> call(resolver, "media/get", new JSONObject().put("mediaId", 1)));
        check(call(resolver, "media/get", new JSONObject().put("mediaId", 1).put("mediaType", "video")).getString("mediaType").equals("video"), "Type disambiguation");
        fails("INVALID_MEDIA_TYPE", () -> call(resolver, "media/get", new JSONObject().put("mediaId", 1).put("mediaType", "all")));
        for (Object invalid : new Object[]{0, -1, "1", 1.5, JSONObject.NULL})
            fails("INVALID_MEDIA_ID", () -> call(resolver, "media/get", new JSONObject().put("mediaId", invalid)));

        JSONObject target = new JSONObject().put("mediaId", 4).put("mediaType", "video");
        check(call(resolver, "media/favorite", new JSONObject(target.toString()).put("favorite", true)).getBoolean("isFavorite"), "Favorite verified");
        check(resolver.lastUri.toString().endsWith("/video/media/4"), "Correct video update URI");
        fails("INVALID_ARGUMENT", () -> call(resolver, "media/favorite", target));
        fails("INVALID_ARGUMENT", () -> call(resolver, "media/favorite", new JSONObject(target.toString()).put("favorite", "true")));
        check(call(resolver, "media/trash", target).getBoolean("isTrashed"), "Trash verified through MATCH_INCLUDE");
        long expiry = (long) resolver.lastUpdate.get("date_expires");
        check(Math.abs(expiry - System.currentTimeMillis() / 1000L - 30L * 86400L) < 3, "30 day expiry");
        fails("PHOTO_NOT_FOUND", () -> call(resolver, "media/favorite", new JSONObject(target.toString()).put("favorite", false)));
        check(!call(resolver, "media/restore", target).getBoolean("isTrashed"), "Restore finds trash then verifies published row");
        check(resolver.lastUpdate.containsKey("date_expires") && resolver.lastUpdate.get("date_expires") == null, "Restore clears expiry");
        check(!call(resolver, "media/restore", target).getBoolean("isTrashed"), "Restore idempotent");
        resolver.ignoreWrite = true;
        fails("PHOTO_UPDATE_NOT_VERIFIED", () -> call(resolver, "media/trash", target));
        resolver.ignoreWrite = false; resolver.updated = 0;
        fails("PHOTO_UPDATE_NOT_VERIFIED", () -> call(resolver, "media/trash", target));
        resolver.updated = 1;
        for (JSONObject invalid : List.of(new JSONObject().put("includeTrashed", 1), new JSONObject().put("favoriteOnly", "true")))
            fails("INVALID_ARGUMENT", () -> call(resolver, "media/list", invalid));
        fails("INVALID_TIME_RANGE", () -> call(resolver, "media/list", new JSONObject().put("from", 1)));
        fails("INVALID_PRESET", () -> call(resolver, "media/list", new JSONObject().put("preset", JSONObject.NULL)));
        fails("INVALID_LIMIT", () -> call(resolver, "media/list", new JSONObject().put("limit", 100)));
        fails("PHOTO_ACTION_UNSUPPORTED", () -> call(resolver, "media/delete", target));
        check(resolver.closed == resolver.queries.size(), "All query cursors close");
        resolver.nullCursor = true;
        fails("PHOTO_SOURCE_UNAVAILABLE", () -> call(resolver, "media/list", new JSONObject()));
        resolver.nullCursor = false; resolver.denied = true;
        fails("PHOTO_PERMISSION_DENIED", () -> call(resolver, "media/list", new JSONObject()));
        fails("PHOTO_PERMISSION_DENIED", () -> call(resolver, "media/trash", target));
        pagedLibrary();
        moveChecks();
        albumChecks(Path.of(args[0]).toRealPath());
        saveChecks(Path.of(args[0]).toRealPath());
        System.out.println("PhotosStoreTest: " + checks + " checks passed (MediaStore boundary double)");
    }

    private static void pagedLibrary() throws Exception {
        Resolver many = new Resolver();
        for (int i = 1; i <= 2000; i++) {
            boolean video = i % 2 == 0;
            Object[] row = row(i, video, 0, 0);
            row[8] = i % 4 < 2 ? i * 1000L : 0L;
            row[9] = (long) i;
            row[10] = i % 5 == 0 ? 1 : 0;
            if (i == 1550 || i == 255) row[1] = "VÄR.jpg";
            (video ? many.videos : many.images).add(row);
        }
        JSONObject first = call(many, "media/list", new JSONObject().put("limit", 1));
        check(first.getInt("total") == 2000 && first.getInt("nextOffset") == 1
                && first.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 2000, "Accurate first page across both media types");
        check(many.materialized <= 4, "Only one candidate per date source is read");
        JSONObject next = call(many, "media/list", new JSONObject().put("limit", 3).put("offset", 1));
        check(next.getJSONArray("items").getJSONObject(2).getLong("mediaId") == 1997, "Date fallback and capture time interleave correctly");
        JSONObject filtered = call(many, "media/list", new JSONObject().put("from", 1000001).put("to", 1015001)
                .put("favoriteOnly", true).put("album", "Camera"));
        check(filtered.getInt("total") == 3 && filtered.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 1015,
                "Half-open windows include fallback second boundaries and push down exact filters");
        JSONObject search = call(many, "media/list", new JSONObject().put("query", "vär").put("limit", 1).put("offset", 1));
        check(search.getInt("total") == 2 && search.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 255, "Unicode search across batches");
        int before = many.materialized;
        JSONObject album = call(many, "albums/list", new JSONObject()).getJSONArray("items").getJSONObject(0);
        check(album.getInt("totalCount") == 2000 && album.getLong("latestDateMs") == 2000000
                && many.albumRows == 2000 && many.materialized == before, "Albums stream only group fields");
        check(many.closed == many.queries.size(), "Page cursors closed");
    }

    private static void concurrentSaves(Path path, Path root) throws Exception {
        NativeProviderJobs jobs = new NativeProviderJobs("TestPhotoSave", 2, 1);
        Resolver a = new Resolver(), b = new Resolver();
        a.copying = b.copying = new CountDownLatch(2);
        a.release = b.release = new CountDownLatch(1);
        JSONObject[] tickets = new JSONObject[2];
        int caller = 0;
        for (Resolver resolver : List.of(a, b)) {
            tickets[caller] = jobs.call(caller, "media/save", new JSONObject(), null, true, () -> {
                try (PhotosSource source = PhotosSource.openWithin(path.toString(), List.of(root))) {
                    return PhotosStore.publish(resolver, source, "Taku", null);
                }
            });
            check(tickets[caller].getBoolean("pending"), "No blocking write on the caller");
            fails("OPERATION_BUSY", () -> jobs.call(0, "media/save", new JSONObject(), null, true, () -> new JSONObject()));
            caller++;
        }
        try {
            check(a.copying.await(2, TimeUnit.SECONDS), "Both saves entered the byte copy");
            fails("OPERATION_BUSY", () -> jobs.call(2, "media/save", new JSONObject(), null, true, () -> new JSONObject()));
            Resolver metadata = new Resolver();
            metadata.images.add(row(1, false, 0, 0));
            JSONObject read = PhotosStore.dispatch(0, new Context(metadata), "media/get", new JSONObject().put("mediaId", 1));
            check(read.getLong("mediaId") == 1, "An unrelated lookup succeeds while the save pool is busy");
            fails("OPERATION_NOT_FOUND", () -> jobs.call(1, "operation/cancel", tickets[0], null, true, null));
            jobs.call(0, "operation/cancel", tickets[0], null, true, null);
            fails("OPERATION_CANCELLED", () -> waitFor(jobs, 0, tickets[0]));
            check(a.deletes == 1 && a.images.isEmpty(), "Cancellation discards the pending row before publication");
        } finally { b.release.countDown(); }
        check(waitFor(jobs, 1, tickets[1]).getLong("mediaId") == 100 && b.deletes == 0,
                "The other caller's save completes normally");
    }

    private static JSONObject waitFor(NativeProviderJobs jobs, int caller, JSONObject ticket) throws Exception {
        for (int i = 0; i < 200; i++) {
            JSONObject result = jobs.call(caller, "operation/status", ticket, null, true, null);
            if (!result.optBoolean("pending")) return result;
            Thread.sleep(5);
        }
        throw new AssertionError("Save did not settle");
    }

    private static void moveChecks() throws Exception {
        for (String type : new String[]{"image", "video"}) {
            for (String root : new String[]{"default", "DCIM"}) {
                Resolver r = new Resolver(); (type.equals("video") ? r.videos : r.images).add(row(1, type.equals("video"), 0, 0));
                JSONObject input = new JSONObject().put("mediaId", 1).put("album", "旅行");
                if (!root.equals("default")) input.put("root", root);
                JSONObject result = call(r, "media/move", input);
                String expected = root.equals("default") ? (type.equals("video") ? "Movies" : "Pictures") : root;
                check(result.getString("relativePath").equals(expected + "/旅行/") && result.getString("previousRelativePath").equals("DCIM/Camera/"), "Move default and explicit root for " + type);
                check(result.getString("album").equals("旅行") && r.lastUri.toString().contains(type.equals("video") ? "/video/media/" : "/images/media/"), "Correct authoritative collection");
            }
            Resolver r = new Resolver(); (type.equals("video") ? r.videos : r.images).add(row(1, type.equals("video"), 0, 0));
            JSONObject input = new JSONObject().put("mediaId", 1).put("album", "Trips");
            fails("INVALID_ALBUM_ROOT", () -> call(r, "media/move", new JSONObject(input.toString()).put("root", type.equals("video") ? "Pictures" : "Movies")));
            check(r.lastUpdate == null, "Invalid root rejected before update");
            fails("PHOTO_CHANGED_SINCE_APPROVAL", () -> call(r, "media/move", new JSONObject(input.toString()).put("expectedMedia", "stale")));
            Object[] selected = (type.equals("video") ? r.videos : r.images).get(0);
            input.put("expectedMedia", call(r, "media/get", input).getString("revision"));
            selected[14] = 18L;
            fails("PHOTO_CHANGED_SINCE_APPROVAL", () -> call(r, "media/move", input));
            check(r.lastUpdate == null, "Same-size edit rejected before update");
            input.put("expectedMedia", call(r, "media/get", input).getString("revision"));
            r.moveDuringUpdate = true;
            fails("PHOTO_CHANGED_SINCE_APPROVAL", () -> call(r, "media/move", input));
            check(selected[3].equals("DCIM/Elsewhere/"), "Concurrent move preserved");
        }
        Resolver ambiguous = new Resolver(); ambiguous.images.add(row(1, false, 0, 0)); ambiguous.videos.add(row(1, true, 0, 0));
        JSONObject input = new JSONObject().put("mediaId", 1).put("album", "Trips");
        fails("PHOTO_AMBIGUOUS_ID", () -> call(ambiguous, "media/move", input));
        check(call(ambiguous, "media/move", new JSONObject(input.toString()).put("mediaType", "video")).getString("relativePath").equals("Movies/Trips/"), "Move disambiguation");
        Resolver trashed = new Resolver(); trashed.images.add(row(1, false, 1, 0));
        fails("PHOTO_NOT_FOUND", () -> call(trashed, "media/move", input));
        for (int scenario = 0; scenario < 6; scenario++) {
            Resolver r = new Resolver(); r.images.add(row(1, false, 0, 0));
            r.ignoreWrite = scenario == 0; r.updated = scenario == 1 ? 0 : 1; r.wrongAlbum = scenario == 2;
            r.wrongPath = scenario == 3; r.wrongMoveSize = scenario == 4; r.missingMove = scenario == 5;
            fails(scenario == 1 ? "PHOTO_CHANGED_SINCE_APPROVAL" : "PHOTO_UPDATE_NOT_VERIFIED", () -> call(r, "media/move", input));
        }
    }

    private static void albumChecks(Path temp) throws Exception {
        Path base = Files.createDirectory(temp.resolve("albums"));
        PhotosSource.AlbumIo io = new PhotosSource.AlbumIo() {
            private Path host(Path path) {
                String value = path.toString(), prefix = "/proc/self/fd/";
                if (!value.startsWith(prefix)) return path;
                String[] parts = value.substring(prefix.length()).split("/", 2);
                Path pinned = Path.of(android.system.Os.descriptorPath(Integer.parseInt(parts[0])));
                return parts.length == 1 ? pinned : pinned.resolve(parts[1]);
            }
            @Override public void create(Path path) throws IOException { Files.createDirectory(host(path)); }
            @Override public java.nio.file.attribute.BasicFileAttributes attributes(Path path, boolean noFollow) throws IOException {
                return PhotosSource.AlbumIo.super.attributes(host(path), noFollow);
            }
        };
        for (String root : new String[]{"Pictures", "Movies", "DCIM"}) {
            JSONObject input = new JSONObject().put("album", "旅行").put("root", root);
            JSONObject created = PhotosStore.createAlbum(input, base::resolve, io);
            check(created.getBoolean("created") && !created.getBoolean("alreadyExisted") && Files.isDirectory(base.resolve(root).resolve("旅行")), "Authoritative album directory created");
            check(created.getString("relativePath").equals(root + "/旅行/"), "Exact relative path");
            check(PhotosStore.createAlbum(input, base::resolve, io).getBoolean("alreadyExisted"), "Existing album idempotent");
        }
        JSONObject defaults = PhotosStore.createAlbum(new JSONObject().put("album", "Default"), base::resolve, io);
        check(defaults.getString("relativePath").equals("Pictures/Default/"), "Create default Pictures");
        check(call(new Resolver(), "albums/list", new JSONObject()).getInt("total") == 0, "Empty directories do not invent MediaStore albums");
        Path root = base.resolve("Pictures"), outside = Files.createDirectory(base.resolve("Outside"));
        Files.createSymbolicLink(root.resolve("Link"), outside);
        fails("PHOTO_SYMLINK_REJECTED", () -> PhotosSource.createAlbum(root, "Link", io));
        Path linkedRoot = Files.createSymbolicLink(base.resolve("LinkedRoot"), root);
        fails("PHOTO_SYMLINK_REJECTED", () -> PhotosSource.createAlbum(linkedRoot, "Album", io));
        Files.writeString(root.resolve("File"), "existing");
        fails("PHOTO_INVALID_ALBUM", () -> PhotosSource.createAlbum(root, "File", io));
        for (String invalid : new String[]{"", "..", ".secret", "a/b", "a\\b", "a\u202eb", "a\nb", "a\0b", "x".repeat(65)})
            fails("INVALID_ALBUM", () -> PhotosStore.createAlbum(new JSONObject().put("album", invalid), base::resolve, io));
        for (String invalid : new String[]{"Download", "pictures", "../Pictures", "Pictures/"})
            fails("INVALID_ALBUM_ROOT", () -> PhotosStore.createAlbum(new JSONObject().put("album", "A").put("root", invalid), base::resolve, io));
        Path sealed = Files.createDirectory(base.resolve("sealed")); Path matched = Files.createDirectory(sealed.resolve("Pictures"));
        Files.setPosixFilePermissions(sealed, java.nio.file.attribute.PosixFilePermissions.fromString("--x--x--x"));
        try { check(PhotosSource.createAlbum(matched, "Album", io), "Root pinned directly beneath search-only ancestor"); }
        finally { Files.setPosixFilePermissions(sealed, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")); }
        Path swap = Files.createDirectory(base.resolve("Swap"));
        android.system.Os.afterOpen = opened -> {
            if (opened.equals(swap.toString())) { android.system.Os.afterOpen = null; Files.move(swap, base.resolve("Moved")); Files.createSymbolicLink(swap, outside); }
        };
        try { fails("PHOTO_SYMLINK_REJECTED", () -> PhotosSource.createAlbum(swap, "Pinned", io)); }
        finally { android.system.Os.afterOpen = null; }
        check(!Files.exists(outside.resolve("Pinned")) && Files.isDirectory(base.resolve("Moved/Pinned")), "Root swap cannot redirect write into symlink target");
    }

    private static void saveChecks(Path temp) throws Exception {
        Path root = Files.createDirectories(temp.resolve("store-save"));
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
        Path path = Files.write(root.resolve("image.txt"), png);
        concurrentSaves(path, root);
        Resolver success = new Resolver();
        try (PhotosSource source = PhotosSource.openWithin(path.toString(), List.of(root))) {
            JSONObject saved = PhotosStore.publish(success, source, "Taku", null);
            check(saved.getString("displayName").endsWith(".png") && saved.getString("mimeType").equals("image/png"), "Generated filename and MIME from magic");
            check(saved.getString("relativePath").equals("Pictures/Taku/") && saved.getLong("sizeBytes") == png.length, "Published library record verified");
            check(java.util.Arrays.equals(success.savedBytes, png) && success.deletes == 0, "Bytes persisted; successful save retained");
        }
        String[] errors = {"PHOTO_SAVE_FAILED", "PHOTO_SAVE_FAILED", "SIMULATED_OUTPUT_FAILURE", "PHOTO_SAVE_NOT_VERIFIED", "PHOTO_SAVE_NOT_VERIFIED", "PHOTO_NOT_FOUND"};
        for (int scenario = 0; scenario < errors.length; scenario++) {
            Resolver failure = new Resolver();
            failure.images.add(row(7, false, 0, 0));
            failure.nullInsert = scenario == 0;
            failure.nullOutput = scenario == 1;
            failure.failOutput = scenario == 2;
            failure.updated = scenario == 3 ? 0 : 1;
            failure.incorrectSize = scenario == 4;
            failure.ignoreWrite = scenario == 5;
            String error = errors[scenario];
            try (PhotosSource source = PhotosSource.openWithin(path.toString(), List.of(root))) {
                fails(error, () -> PhotosStore.publish(failure, source, "Taku", "custom.png"));
            }
            check(failure.deletes == (scenario == 0 ? 0 : 1) && failure.images.size() == 1 && failure.images.get(0)[0].equals(7L), "Failed save cleans only its new row: " + scenario);
        }
    }
}
