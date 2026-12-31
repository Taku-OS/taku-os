package org.agentos.assistant;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.json.JSONObject;

public final class PhotosLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static long ms(String value) { return Instant.parse(value).toEpochMilli(); }
    private static PhotosLogic.Media media(long id, String type, String album, String path, long taken, long added, boolean favorite, boolean trash) {
        return new PhotosLogic.Media(id, type, "Trip " + id + (type.equals("video") ? ".mp4" : ".jpg"), album, path,
                type.equals("video") ? "video/mp4" : "image/jpeg", 123, 100, 200, type.equals("video") ? 3000 : 0,
                taken, added, favorite, trash, "external_primary", 1);
    }
    private static PhotosLogic.Filter filter(String type, String album, String query, PhotosLogic.Window window, boolean favorite, boolean trash) {
        return new PhotosLogic.Filter(type, album, query, window, favorite, trash);
    }
    private static void window(String preset, String zone, String now, String from, String to) {
        var w = PhotosLogic.timeWindow(preset, null, null, ZoneId.of(zone), ms(now));
        check(w.from() == ms(from) && w.to() == ms(to), "Local preset: " + preset + " " + zone);
    }

    public static void main(String[] args) throws Exception {
        for (String type : new String[]{"all", "image", "video"})
            check(PhotosLogic.mediaType("\u3000" + type.toUpperCase(java.util.Locale.ROOT) + " \n").equals(type), "Type normalization");
        for (String type : new String[]{null, "", "images", "audio", "image/video"}) fails("INVALID_MEDIA_TYPE", () -> PhotosLogic.mediaType(type));
        check(PhotosLogic.timeWindow(null, null, null, ZoneId.of("UTC"), 0) == null, "Default window unbounded");
        window("today", "Asia/Shanghai", "2026-12-24T16:01:00Z", "2026-12-24T16:00:00Z", "2026-12-25T16:00:00Z");
        window("yesterday", "Asia/Shanghai", "2026-12-24T16:01:00Z", "2026-12-23T16:00:00Z", "2026-12-24T16:00:00Z");
        window("last_7_days", "Asia/Shanghai", "2026-01-01T01:00:00Z", "2025-12-25T16:00:00Z", "2026-01-01T16:00:00Z");
        window("today", "America/New_York", "2026-03-08T16:00:00Z", "2026-03-08T05:00:00Z", "2026-03-09T04:00:00Z");
        window("today", "America/New_York", "2026-11-01T16:00:00Z", "2026-11-01T04:00:00Z", "2026-11-02T05:00:00Z");
        window("last_7_days", "America/New_York", "2026-03-10T16:00:00Z", "2026-03-04T05:00:00Z", "2026-03-11T04:00:00Z");
        for (Long[] range : new Long[][]{{0L, null}, {null, 1L}, {1L, 1L}, {2L, 1L}})
            fails("INVALID_TIME_RANGE", () -> PhotosLogic.timeWindow(null, range[0], range[1], ZoneId.of("UTC"), 0));
        fails("INVALID_TIME_RANGE", () -> PhotosLogic.timeWindow("today", 0L, 1L, ZoneId.of("UTC"), 0));
        fails("INVALID_PRESET", () -> PhotosLogic.timeWindow("week", null, null, ZoneId.of("UTC"), 0));
        check(PhotosLogic.timeWindow(null, 0L, ms("2026-01-01T00:00:00Z"), ZoneId.of("UTC"), 0).from() == 0, "Long archive ranges supported");

        var a = media(1, "image", "Camera", "DCIM/Camera/", 1000, 20, true, false);
        var b = media(2, "video", "Camera", "DCIM/Camera/", 0, 3, false, false);
        var c = media(3, "image", "Camera", "Pictures/Camera/", 3000, 1, false, false);
        var trash = media(4, "image", "Hidden", "Pictures/Hidden/", 5000, 1, true, true);
        var all = filter("all", null, "", null, false, false);
        List<PhotosLogic.Media> rows = List.of(a, b, trash, c);
        check(a.effectiveTimeMs() == 1000 && b.effectiveTimeMs() == 3000, "Positive capture time wins; seconds fallback converts to ms");
        check(PhotosLogic.list(rows, all, 20, 0).items().equals(List.of(c, b, a)), "Combined newest-first then ID descending; trash hidden");
        check(PhotosLogic.list(rows, filter("all", null, "", null, false, true), 20, 0).items().get(0).equals(trash), "Trash explicit opt-in");
        check(PhotosLogic.list(rows, filter("image", null, "", null, false, false), 20, 0).items().equals(List.of(c, a)), "Image-only");
        check(PhotosLogic.list(rows, filter("video", null, "", null, false, false), 20, 0).items().equals(List.of(b)), "Video-only");
        check(PhotosLogic.matches(a, filter("all", "Camera", "", null, false, false))
                && !PhotosLogic.matches(a, filter("all", "camera", "", null, false, false)), "Album exact, case-sensitive");
        for (String query : new String[]{"TRIP", "cameRA", "dCiM/"}) check(PhotosLogic.matches(a, filter("all", null, query, null, false, false)), "Query field " + query);
        check(!PhotosLogic.matches(a, filter("all", null, "missing", null, false, false)), "Query miss");
        check(PhotosLogic.list(rows, filter("all", null, "", null, true, false), 20, 0).items().equals(List.of(a)), "Favorite excludes trash");
        check(PhotosLogic.list(rows, filter("all", null, "", new PhotosLogic.Window(1000, 3000), false, false), 20, 0).items().equals(List.of(a)), "Half-open range");
        var page = PhotosLogic.list(rows, all, 2, 0);
        check(page.total() == 3 && page.nextOffset() == 2 && page.limit() == 2 && page.offset() == 0, "Pagination metadata");
        check(PhotosLogic.list(rows, all, 2, 2).items().equals(List.of(a)) && PhotosLogic.list(rows, all, 2, 2).nextOffset() == null, "Last page");
        check(PhotosLogic.list(rows, all, 50, Integer.MAX_VALUE).items().isEmpty(), "Large offset without overflow");
        for (int limit : new int[]{0, -1, 51}) fails("INVALID_LIMIT", () -> PhotosLogic.list(rows, all, limit, 0));
        fails("INVALID_OFFSET", () -> PhotosLogic.list(rows, all, 1, -1));
        check(PhotosLogic.list(List.of(), all, 20, 0).total() == 0, "Empty library");

        var albums = PhotosLogic.albums(rows, "all", 50, 0);
        check(albums.total() == 2 && albums.items().get(0).relativePath().equals("DCIM/Camera/"), "Same album in separate paths; deterministic path tie-breaker");
        var camera = albums.items().get(0);
        check(camera.imageCount() == 1 && camera.videoCount() == 1 && camera.totalCount() == 2 && camera.latestDateMs() == 3000, "Album counts and fallback latest time");
        check(PhotosLogic.albums(rows, "video", 100, 0).items().get(0).imageCount() == 0, "Album media filter");
        check(PhotosLogic.albums(rows, "all", 1, 0).nextOffset() == 1 && PhotosLogic.albums(rows, "all", 50, 1).nextOffset() == null, "Album pages");
        fails("INVALID_LIMIT", () -> PhotosLogic.albums(rows, "all", 101, 0));
        var older = media(9, "image", "A", "Pictures/A/", 2000, 0, false, false);
        var newer = media(10, "image", "Z", "Pictures/Z/", 4000, 0, false, false);
        check(PhotosLogic.albums(List.of(older, newer, a), "all", 50, 0).items().get(0).album().equals("Z"), "Album date precedes name");
        check(PhotosLogic.albums(List.of(media(11, "image", "Z", "Z/", 1000, 0, false, false), a), "all", 50, 0).items().get(0).album().equals("Camera"), "Album name tie-breaker");

        check(PhotosLogic.saveAlbum(null).equals("Taku") && PhotosLogic.saveAlbum(" 旅行_2026-12 ").equals("旅行_2026-12"), "Default and CJK album");
        check(PhotosLogic.saveAlbum("A".repeat(64)).length() == 64, "Max album");
        for (String album : new String[]{"", " ", ".secret", "a..b", "a/b", "a\\b", "a\0b", "a\nb", "x".repeat(65), "😀", "a:b", "a\u202eb", "a\u200db"})
            fails("INVALID_ALBUM", () -> PhotosLogic.saveAlbum(album));
        fails("INVALID_ALBUM", () -> PhotosLogic.album(null));
        check(PhotosLogic.albumRoot(null, "video").equals("Movies") && PhotosLogic.albumRoot(null, "image").equals("Pictures"), "Type-specific default roots");
        fails("INVALID_ALBUM_ROOT", () -> PhotosLogic.albumRoot("Pictures", "video"));
        fails("INVALID_ALBUM_ROOT", () -> PhotosLogic.albumRoot("Movies", "image"));
        check(PhotosLogic.displayName(null) == null && PhotosLogic.displayName("照片 1.png").equals("照片 1.png"), "Safe filename");
        check(PhotosLogic.displayName("x".repeat(120)).length() == 120, "Max filename");
        for (String name : new String[]{"", " ", "../a", "a..jpg", "a/b.jpg", "a\\b.jpg", "a\0b", "a\nb", "a\u202eb.jpg", ".hidden", "x".repeat(121)})
            fails("INVALID_DISPLAY_NAME", () -> PhotosLogic.displayName(name));
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
        check(PhotosLogic.sniffImage(png).mimeType().equals("image/png"), "PNG signature");
        check(PhotosLogic.sniffImage(new byte[]{-1, -40, -1, 0}).extension().equals("jpg"), "JPEG signature");
        for (String gif : new String[]{"GIF87a", "GIF89a"}) check(PhotosLogic.sniffImage(gif.getBytes()).mimeType().equals("image/gif"), "GIF signature");
        for (String chunk : new String[]{"VP8 ", "VP8L", "VP8X"}) check(PhotosLogic.sniffImage(("RIFF1234WEBP" + chunk).getBytes()).extension().equals("webp"), "WebP signature");
        for (byte[] bytes : new byte[][]{null, {}, {-1, -40}, "GIF88a".getBytes(), "RIFF1234WAVEdata".getBytes(), "RIFF1234WEBPjunk".getBytes(), "<svg/>".getBytes(), "video.mp4".getBytes()})
            fails("PHOTO_UNSUPPORTED_FORMAT", () -> PhotosLogic.sniffImage(bytes));

        JSONObject item = PhotosStore.item(b);
        check(item.getLong("dateAddedMs") == 3000 && item.getString("dateIso").equals("1970-01-01T00:00:03Z") && item.getLong("durationMs") == 3000, "Public units and video duration");
        check(!item.has("readUri") && !PhotosStore.item(trash).has("readUri"), "No video/trash byte URI");
        check(PhotosStore.item(a).getString("readUri").equals("content://org.agentos.assistant.photos/images/1"), "Legacy image read URI");
        check(NativeAppAccess.parseLimit(new JSONObject(), 20, 50) == 20 && NativeAppAccess.parseLimit(new JSONObject(), 50, 100) == 50, "List and albums defaults");

        sourceChecks(Path.of(args[0]).toRealPath(), png);
        System.out.println("PhotosLogicTest: " + checks + " checks passed");
    }

    private static void sourceChecks(Path temp, byte[] png) throws Exception {
        Path work = Files.createDirectories(temp.resolve("work")), tmp = Files.createDirectories(temp.resolve("tmp"));
        List<Path> roots = List.of(work, tmp);
        Path image = Files.write(work.resolve("image.png"), png);
        try (PhotosSource source = PhotosSource.openWithin(image.toString(), roots)) {
            var out = new ByteArrayOutputStream(); source.copyTo(out);
            check(source.size == png.length && source.format.extension().equals("png") && java.util.Arrays.equals(out.toByteArray(), png), "Sniff and copy same open file");
        }
        Path second = Files.write(tmp.resolve("image.jpeg"), png);
        try (PhotosSource source = PhotosSource.openWithin(second.toString(), roots)) { check(source.format.extension().equals("png"), "Ignore spoofed extension; both roots accepted"); }
        Path linkedFile = Files.createSymbolicLink(work.resolve("linked.png"), image);
        Path linkedParent = Files.createSymbolicLink(work.resolve("linked-dir"), tmp);
        Path sibling = Files.createDirectories(temp.resolve("work-escape"));
        Files.write(sibling.resolve("image.png"), png);
        for (String path : new String[]{"relative.png", "", "x\0y", temp.resolve("absent").toString(), work.toString(),
                linkedFile.toString(), linkedParent.resolve("image.jpeg").toString(), sibling.resolve("image.png").toString(),
                work.resolve("../tmp/image.jpeg").toString(), work.resolve("./image.png").toString(), work.resolve("missing.png").toString()})
            fails("PHOTO_INVALID_SOURCE", () -> PhotosSource.openWithin(path, roots));
        Path folder = Files.createDirectories(work.resolve("pinned"));
        Files.write(folder.resolve("photo.png"), png);
        Path outside = Files.createDirectories(temp.resolve("outside"));
        Files.writeString(outside.resolve("photo.png"), "outside secret");
        android.system.Os.afterOpen = opened -> {
            if (opened.endsWith("/pinned")) {
                android.system.Os.afterOpen = null;
                Files.move(folder, work.resolve("moved"));
                Files.createSymbolicLink(folder, outside);
            }
        };
        try (PhotosSource source = PhotosSource.openWithin(folder.resolve("photo.png").toString(), roots)) {
            var out = new ByteArrayOutputStream(); source.copyTo(out);
            check(java.util.Arrays.equals(out.toByteArray(), png), "Parent swap after open stays on pinned directory FD");
        } finally { android.system.Os.afterOpen = null; }
        fails("PHOTO_INVALID_SOURCE", () -> PhotosSource.openWithin(folder.resolve("photo.png").toString(), roots));
        Files.delete(folder);
        Files.move(work.resolve("moved"), folder);
        android.system.Os.afterOpen = opened -> {
            if (opened.endsWith("/work")) {
                android.system.Os.afterOpen = null;
                Files.move(folder, work.resolve("moved"));
                Files.createSymbolicLink(folder, outside);
            }
        };
        try { fails("PHOTO_INVALID_SOURCE", () -> PhotosSource.openWithin(folder.resolve("photo.png").toString(), roots)); }
        finally { android.system.Os.afterOpen = null; }
        try (PhotosSource source = PhotosSource.openWithin(image.toString(), roots)) {
            Files.move(image, work.resolve("original.png"));
            Files.createSymbolicLink(image, outside.resolve("photo.png"));
            var out = new ByteArrayOutputStream(); source.copyTo(out);
            check(java.util.Arrays.equals(out.toByteArray(), png), "Read stays on opened file FD after final path swap");
        }
        Files.delete(image); Files.move(work.resolve("original.png"), image);
        Path empty = Files.createFile(work.resolve("empty"));
        fails("PHOTO_SIZE_LIMIT", () -> PhotosSource.openWithin(empty.toString(), roots));
        try (RandomAccessFile large = new RandomAccessFile(empty.toFile(), "rw")) { large.setLength(PhotosLogic.MAX_BYTES + 1); }
        fails("PHOTO_SIZE_LIMIT", () -> PhotosSource.openWithin(empty.toString(), roots));
        Path bad = Files.writeString(work.resolve("fake.jpg"), "not an image");
        fails("PHOTO_UNSUPPORTED_FORMAT", () -> PhotosSource.openWithin(bad.toString(), roots));
        try (PhotosSource source = PhotosSource.openWithin(image.toString(), roots)) {
            Files.write(image, new byte[]{1, 2, 3});
            fails("PHOTO_SOURCE_CHANGED", () -> source.copyTo(new ByteArrayOutputStream()));
        }
        Files.write(image, png);
        try (PhotosSource source = PhotosSource.openWithin(image.toString(), roots)) {
            Files.write(image, new byte[32]);
            fails("PHOTO_SOURCE_CHANGED", () -> source.copyTo(new ByteArrayOutputStream()));
        }
        // Search-only (0111) ancestor above allowed root must still succeed (mirrors Android /data/local 0751 for UID 1000).
        Path sealedParent = Files.createDirectory(temp.resolve("sealed"));
        Path sealedWork = Files.createDirectory(sealedParent.resolve("work"));
        Path sealedImg = Files.write(sealedWork.resolve("ok.png"), png);
        Files.setPosixFilePermissions(sealedParent, java.nio.file.attribute.PosixFilePermissions.fromString("--x--x--x"));
        try (PhotosSource source = PhotosSource.openWithin(sealedImg.toString(), List.of(sealedWork))) {
            var out = new ByteArrayOutputStream(); source.copyTo(out);
            check(java.util.Arrays.equals(out.toByteArray(), png), "Search-only ancestor above allowed root stays readable");
        } finally {
            Files.setPosixFilePermissions(sealedParent, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }
}
