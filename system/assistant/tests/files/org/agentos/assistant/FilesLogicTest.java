package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

public final class FilesLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static void fails(String code, Runnable action) {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static FilesLogic.FileItem file(long id, String name, String path, long added, long modified, boolean trash) {
        return new FilesLogic.FileItem(id, name, path, "application/pdf", 100, added, modified, trash, "external_primary", 1);
    }
    private static FilesLogic.Filter filter(String collection, String query, String extension, String mime, FilesLogic.Window window, boolean trash) {
        return new FilesLogic.Filter(collection, query, extension, mime, window, trash);
    }

    public static void main(String[] args) {
        check(FilesLogic.collection("\u3000DoWnLoAdS\u00a0").equals("downloads"), "Unicode separator normalization works on Android");
        for (String invalid : new String[]{null, "", "download", "DCIM", "all documents"}) fails("INVALID_COLLECTION", () -> FilesLogic.collection(invalid));
        for (String path : new String[]{"Download/", "Download/Receipts/", "Documents/Work/"}) check(FilesLogic.pathCollection(path) != null, "Visible scope " + path);
        for (String path : new String[]{null, "Download", "Downloads/", "DCIM/", "Android/data/", "/Download/", "Download/../DCIM/", "Download/.secret/", "Documents/./", "Documents/\\x", "Documents/a\0/"})
            check(FilesLogic.pathCollection(path) == null, "Excluded path " + path);
        check(FilesLogic.extractExtension("Report.PDF").equals("pdf") && FilesLogic.extractExtension("archive.tar.GZ").equals("gz"), "Last lowercase extension");
        for (String name : new String[]{null, ".profile", "README", "file.", "file.bad ext", "file.abcdefghijklmnopq"}) check(FilesLogic.extractExtension(name).isEmpty(), "No valid suffix");
        check(FilesLogic.extension("PDF").equals("pdf"), "Filter normalization");
        for (String ext : new String[]{null, "", ".pdf", "a/b", "a b", "é", "a".repeat(17)}) fails("INVALID_EXTENSION", () -> FilesLogic.extension(ext));
        check(FilesLogic.mimePrefix("Application/PDF").equals("application/pdf"), "MIME case normalization");
        for (String mime : new String[]{null, "", "text/*", "a b", "text/plain;charset=utf-8", "a".repeat(129)}) fails("INVALID_MIME", () -> FilesLogic.mimePrefix(mime));
        for (String ext : new String[]{"txt", "MD", "csv", "tsv", "json", "xml", "log", "yaml", "yml"}) check(FilesLogic.isTextReadable("application/octet-stream", ext), "Text extension " + ext);
        for (String mime : new String[]{"text/plain", "TEXT/CSV", "application/json", "application/xml"}) check(FilesLogic.isTextReadable(mime, ""), "Text MIME " + mime);
        for (String mime : new String[]{"application/pdf", "image/png", "application/octet-stream", "application/javascript", "application/zip"}) check(!FilesLogic.isTextReadable(mime, "pdf"), "Binary classification");

        var a = file(1, "Invoice.PDF", "Download/Receipts/", 100, 300, false);
        var b = file(3, "Report.PDF", "Documents/", 300, 0, false);
        var c = file(2, "Old.pdf", "Download/", 200, 0, true);
        var all = filter("all", "", null, null, null, false);
        List<FilesLogic.FileItem> rows = List.of(a, c, b, file(9, "hidden.pdf", "Android/data/", 999, 999, false), file(10, ".hidden.pdf", "Download/", 999, 999, false));
        var page = FilesLogic.list(rows, all, 1, 0);
        check(page.total() == 2 && page.items().get(0).fileId() == 3 && page.nextOffset() == 1, "Modified fallback, descending tie-break and scope before pagination");
        page = FilesLogic.list(rows, all, 1, 1);
        check(page.items().get(0).fileId() == 1 && page.nextOffset() == null, "Last page");
        check(FilesLogic.list(rows, all, 50, Integer.MAX_VALUE).items().isEmpty(), "Large offset without overflow");
        check(FilesLogic.list(rows, filter("all", "", null, null, null, true), 50, 0).total() == 3, "Explicit trash inclusion");
        check(FilesLogic.list(rows, filter("downloads", "RECEIPTS", "PDF", "APPLICATION/", null, false), 20, 0).items().equals(List.of(a)), "Combined path, collection, extension and MIME filters");
        check(FilesLogic.matches(a, filter("all", "invoice", null, null, null, false)), "Filename search");
        check(FilesLogic.matches(a, filter("all", "application/pdf", null, null, null, false)), "MIME search");
        check(!FilesLogic.matches(a, filter("all", "", "txt", null, null, false)), "Extension excludes");
        check(!FilesLogic.matches(a, filter("all", "", null, "text/", null, false)), "MIME excludes");
        check(FilesLogic.matches(a, filter("all", "", null, null, new FilesLogic.Window(300, 301), false)), "Inclusive lower time bound");
        check(!FilesLogic.matches(a, filter("all", "", null, null, new FilesLogic.Window(0, 300), false)), "Exclusive upper time bound");
        for (int limit : new int[]{0, 51}) fails("INVALID_LIMIT", () -> FilesLogic.list(rows, all, limit, 0));
        fails("INVALID_OFFSET", () -> FilesLogic.list(rows, all, 20, -1));
        check(!FilesLogic.inScope(new FilesLogic.FileItem(5, "Directory", "Download/", null, 0, 0, 0, false, "external_primary", 1)), "Directory row excluded");

        ZoneId zone = ZoneId.of("America/New_York"); long now = Instant.parse("2026-03-08T17:00:00Z").toEpochMilli();
        var today = FilesLogic.timeWindow("today", null, null, zone, now);
        check(today.to() - today.from() == 23 * 3600000L, "DST local day is not fixed 24 hours");
        check(FilesLogic.timeWindow("yesterday", null, null, zone, now).to() == today.from(), "Yesterday ends at today's local midnight");
        check(FilesLogic.timeWindow("last_7_days", null, null, zone, now).to() == today.to(), "Seven calendar dates include today");
        check(FilesLogic.timeWindow(null, null, null, zone, now) == null, "Default time is unbounded");
        check(FilesLogic.timeWindow(null, 1L, 5L, zone, now).equals(new FilesLogic.Window(1, 5)), "Explicit time window");
        fails("INVALID_PRESET", () -> FilesLogic.timeWindow("week", null, null, zone, now));
        fails("INVALID_TIME_RANGE", () -> FilesLogic.timeWindow("today", 1L, 2L, zone, now));
        fails("INVALID_TIME_RANGE", () -> FilesLogic.timeWindow(null, 1L, null, zone, now));
        fails("INVALID_TIME_RANGE", () -> FilesLogic.timeWindow(null, 2L, 1L, zone, now));
        check(FilesLogic.targetPath("Documents/Work/2026").equals("Documents/Work/2026/"), "Trailing slash normalized");
        check(FilesLogic.targetPath("Download/" + "a/".repeat(7)).endsWith("/"), "Eight segments accepted");
        for (String path : new String[]{"download/", "DOCUMENTS/", "Download//", "Download/a//b", "Download/./a/", "Download/../", "Download/.hidden/", "Download/a\u202eb/", "Download/a\u200db/", "Download/a\nb/", "Download/a:b/", "Download/a?b/", "Download/a*/", "Documents/" + "a/".repeat(8), "Download/" + "a".repeat(231)})
            fails("INVALID_TARGET_PATH", () -> FilesLogic.targetPath(path));
        for (String name : new String[]{null, "", " ", ".", "..", ".hidden", "a/b", "a\\b", "a:b", "a*b", "a?b", "a\"b", "a<b", "a>b", "a|b", "a\0b", "a\nb", "a\u202eb", "a\u200db", "a".repeat(201)})
            fails("INVALID_NEW_NAME", () -> FilesLogic.newName(name));
        check(FilesLogic.newName("发票 2026.pdf").equals("发票 2026.pdf") && FilesLogic.newName("a".repeat(200)).length() == 200, "Filename bounds and CJK");
        check(FilesLogic.sameDestination(file(55, "Straße.PDF", "Documents/Café/", 1, 1, false), "Documents/Cafe\u0301/", "STRASSE.pdf"), "Unicode casefold/normalization collision");
        System.out.println("FilesLogicTest: " + checks + " checks passed");
    }
}
