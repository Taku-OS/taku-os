package org.agentos.assistant;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

public final class FilesStoreTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject call(Source source, String method, String json) throws Exception { return FilesStore.call(source, method, new JSONObject(json)); }

    private static final class Source implements FilesStore.Source {
        final Map<Long, FilesLogic.FileItem> rows = new LinkedHashMap<>();
        final List<Boolean> includes = new ArrayList<>();
        byte[] bytes = "Hello 世界\n".getBytes(StandardCharsets.UTF_8);
        int opens, closes, updates, updated = 1;
        boolean denied, denyOpen, denyWrite, missing, nullStream, ignoreWrite, removeAfterWrite;
        Long expires;
        @Override public List<FilesLogic.FileItem> read(Long id, boolean includeTrashed) {
            if (denied) throw new SecurityException("private filename");
            includes.add(includeTrashed);
            return rows.values().stream().filter(row -> (id == null || row.fileId() == id) && (includeTrashed || !row.isTrashed())).toList();
        }
        @Override public InputStream open(long id) throws IOException {
            opens++;
            if (denyOpen) throw new SecurityException("private path");
            if (missing) throw new FileNotFoundException("private path");
            if (nullStream) return null;
            return new ByteArrayInputStream(bytes) { @Override public void close() { closes++; } };
        }
        @Override public int setTrashed(FilesLogic.FileItem selected, boolean trash, Long expiry) {
            long id = selected.fileId();
            if (denyWrite) throw new SecurityException("private path");
            updates++; expires = expiry;
            var old = rows.get(id);
            if (!ignoreWrite && updated == 1) rows.put(id, new FilesLogic.FileItem(id, old.displayName(), old.relativePath(), old.mimeType(),
                    old.sizeBytes(), old.dateAddedMs(), old.dateModifiedMs(), trash, old.volume(), old.generation() + 1));
            if (removeAfterWrite) rows.remove(id);
            return updated;
        }
        @Override public ZoneId zone() { return ZoneId.of("Asia/Shanghai"); }
        @Override public long nowMs() { return 1798084800000L; }
        void put(long id, String name, String path, String mime, long size, boolean trash) {
            rows.put(id, new FilesLogic.FileItem(id, name, path, mime, size, 1000, 2000, trash, "external_primary", 1));
        }
    }

    public static void main(String[] args) throws Exception {
        Source source = new Source();
        source.put(1, "Note.txt", "Download/Work/", "text/plain", source.bytes.length, false);
        source.put(2, "Book.PDF", "Documents/", "application/pdf", 100, false);
        source.put(3, "Trash.csv", "Download/", "text/csv", 20, true);
        source.put(4, "Secret.txt", "Android/data/", "text/plain", 10, false);
        JSONObject listed = call(source, "list", "{}");
        check(listed.getInt("total") == 2 && listed.getInt("limit") == 20 && listed.getInt("offset") == 0 && listed.isNull("nextOffset"), "List defaults and scope");
        check(listed.getString("timezone").equals("Asia/Shanghai") && !source.includes.get(0), "Device zone and trash excluded by default");
        check(listed.getJSONArray("items").getJSONObject(0).getLong("fileId") == 2, "Deterministic ordering");
        check(call(source, "list", "{\"query\":\"TEXT/\",\"extension\":\"TXT\",\"collection\":\"Downloads\"}").getInt("total") == 1, "Validated filters");
        check(call(source, "list", "{\"includeTrashed\":true,\"limit\":1,\"offset\":1}").getInt("nextOffset") == 2, "Include trash with next offset");
        check(call(source, "list", "{\"preset\":\"today\"}").getInt("total") == 0, "Time filtering opt-in");
        JSONObject row = call(source, "get", "{\"fileId\":1}");
        check(row.getString("readUri").equals("content://org.agentos.assistant.files/items/1") && row.getBoolean("textReadable") && row.getString("dateIso").equals("1970-01-01T00:00:02Z"), "Authoritative record fields");
        check(call(source, "get", "{\"fileId\":3}").getBoolean("isTrashed") && !call(source, "get", "{\"fileId\":3}").has("readUri"), "Get includes trash by default, without readUri");
        fails("FILE_NOT_FOUND", () -> call(source, "get", "{\"fileId\":3,\"includeTrashed\":false}"));
        for (long id : new long[]{4, 999}) for (String action : new String[]{"get", "read_text", "trash", "restore"})
            fails("FILE_NOT_FOUND", () -> call(source, action, "{\"fileId\":" + id + "}"));
        check(source.opens == 0 && source.updates == 0, "Out-of-scope items never opened or mutated");

        JSONObject text = call(source, "read_text", "{\"fileId\":1}");
        check(text.getString("text").equals("Hello 世界\n") && !text.getBoolean("truncated") && text.getInt("bytesRead") == source.bytes.length && source.closes == 1, "Complete UTF-8 text and stream close");
        text = call(source, "read_text", "{\"fileId\":1,\"maxBytes\":8}");
        check(text.getString("text").equals("Hello ") && text.getBoolean("truncated") && text.getInt("bytesRead") == 8, "Clipped multibyte suffix without replacement character");
        text = call(source, "read_text", "{\"fileId\":1,\"maxBytes\":9}");
        check(text.getString("text").equals("Hello 世"), "Exact UTF-8 boundary");
        fails("FILE_NOT_TEXT", () -> call(source, "read_text", "{\"fileId\":2}"));
        fails("FILE_NOT_FOUND", () -> call(source, "read_text", "{\"fileId\":3}"));
        source.put(5, "large.txt", "Download/", "text/plain", 1024 * 1024 + 1, false);
        int before = source.opens;
        fails("FILE_TOO_LARGE", () -> call(source, "read_text", "{\"fileId\":5}"));
        check(source.opens == before, "Oversized metadata rejected before open");
        source.bytes = new byte[1024 * 1024 + 1];
        fails("FILE_TOO_LARGE", () -> call(source, "read_text", "{\"fileId\":1}"));
        source.bytes = new byte[]{(byte) 0xff}; source.put(1, "Note.txt", "Download/", "text/plain", 1, false);
        fails("FILE_NOT_TEXT", () -> call(source, "read_text", "{\"fileId\":1}"));
        source.bytes = new byte[]{(byte) 0xe4, (byte) 0xb8}; source.put(1, "Note.txt", "Download/", "text/plain", 2, false);
        fails("FILE_NOT_TEXT", () -> call(source, "read_text", "{\"fileId\":1}"));
        source.bytes = new byte[0]; source.put(1, "Empty.txt", "Download/", "text/plain", 0, false);
        check(call(source, "read_text", "{\"fileId\":1}").getString("text").isEmpty(), "Empty text file allowed");
        source.bytes = new byte[1];
        fails("FILE_CHANGED_DURING_READ", () -> call(source, "read_text", "{\"fileId\":1}"));
        source.missing = true; fails("FILE_NOT_FOUND", () -> call(source, "read_text", "{\"fileId\":1}")); source.missing = false;
        source.nullStream = true; fails("FILE_NOT_FOUND", () -> call(source, "read_text", "{\"fileId\":1}")); source.nullStream = false;
        source.denyOpen = true; fails("FILES_PERMISSION_DENIED", () -> call(source, "read_text", "{\"fileId\":1}")); source.denyOpen = false;

        int updatesBefore = source.updates;
        fails("FILE_CHANGED", () -> call(source, "restore", "{\"fileId\":2}"));
        fails("FILE_CHANGED", () -> call(source, "trash", "{\"fileId\":3}"));
        fails("FILE_CHANGED", () -> call(source, "trash", "{\"fileId\":2,\"expectedRevision\":\"external_primary:2:0:0\"}"));
        check(source.updates == updatesBefore, "A stale selection or trash state must not write");
        source.includes.clear();
        row = call(source, "trash", "{\"fileId\":2}");
        check(row.getBoolean("isTrashed") && !row.has("readUri") && source.expires == source.nowMs() / 1000 + 30L * 86400, "Trash with 30-day expiry");
        check(source.includes.equals(List.of(true, true)), "Trash verification explicitly includes trashed rows");
        source.includes.clear(); row = call(source, "restore", "{\"fileId\":2}");
        check(!row.getBoolean("isTrashed") && row.has("readUri") && source.expires == null && source.includes.equals(List.of(true, true)), "Restore finds trash, clears expiry and verifies");
        source.ignoreWrite = true; fails("FILE_UPDATE_NOT_VERIFIED", () -> call(source, "trash", "{\"fileId\":2}")); source.ignoreWrite = false;
        source.updated = 0; fails("FILE_CHANGED", () -> call(source, "trash", "{\"fileId\":2}")); source.updated = 1;
        source.denyWrite = true; fails("FILES_PERMISSION_DENIED", () -> call(source, "trash", "{\"fileId\":2}")); source.denyWrite = false;
        source.removeAfterWrite = true; fails("FILE_UPDATE_NOT_VERIFIED", () -> call(source, "trash", "{\"fileId\":2}")); source.removeAfterWrite = false;
        source.denied = true; fails("FILES_PERMISSION_DENIED", () -> call(source, "list", "{}")); source.denied = false;

        for (String id : new String[]{"0", "-1", "1.5", "\"1\"", "null", "true"}) fails("INVALID_FILE_ID", () -> call(source, "get", "{\"fileId\":" + id + "}"));
        for (String bytes : new String[]{"0", "131073", "1.5", "\"1\"", "null"}) fails("INVALID_MAX_BYTES", () -> call(source, "read_text", "{\"fileId\":1,\"maxBytes\":" + bytes + "}"));
        for (String[] invalid : new String[][]{{"INVALID_LIMIT", "{\"limit\":51}"}, {"INVALID_OFFSET", "{\"offset\":2147483648}"},
                {"INVALID_COLLECTION", "{\"collection\":null}"}, {"INVALID_EXTENSION", "{\"extension\":\".pdf\"}"}, {"INVALID_MIME", "{\"mimePrefix\":\"text/*\"}"},
                {"INVALID_QUERY", "{\"query\":false}"}, {"INVALID_TIME_RANGE", "{\"from\":1}"}, {"INVALID_ARGUMENT", "{\"includeTrashed\":1}"}})
            fails(invalid[0], () -> call(source, "list", invalid[1]));
        fails("FILES_ACTION_UNSUPPORTED", () -> call(source, "delete", "{}"));
        System.out.println("FilesStoreTest: " + checks + " checks passed (MediaStore source double; no device actions)");
    }
}
