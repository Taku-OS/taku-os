package org.agentos.assistant;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Failure injection at the storage boundary exercises production copy/overwrite orchestration. */
public final class FilesOperationsTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static final class Source implements FilesStore.Source {
        final Map<Long, FilesLogic.FileItem> rows = new LinkedHashMap<>();
        final List<String> events = new ArrayList<>();
        byte[] bytes = {1, 2, 3}; byte[] copied;
        boolean pending, ignoreUpdate, wrongName, wrongPath, wrongSize, trashAfter, missingAfter, nullInsert, nullOutput, failOutput, failClose, failPublish;
        int deletes, opens;
        CountDownLatch copying, release;
        boolean editOnClose;
        Source() { put(1, "source.txt", "Download/", 3, false); }
        void put(long id, String name, String path, long size, boolean trash) { rows.put(id, new FilesLogic.FileItem(id, name, path, "text/plain", size, 1, 2, trash, "external_primary", 1)); }
        @Override public List<FilesLogic.FileItem> read(Long id, boolean includeTrashed) {
            return rows.values().stream().filter(row -> (id == null || row.fileId() == id) && (includeTrashed || !row.isTrashed()) && !(row.fileId() == 100 && pending)).toList();
        }
        @Override public InputStream open(long id) {
            opens++;
            return new ByteArrayInputStream(bytes) {
                @Override public int read(byte[] buffer, int offset, int count) {
                    if (copying != null) {
                        copying.countDown();
                        try { release.await(5, TimeUnit.SECONDS); }
                        catch (InterruptedException ignored) { /* Some streams swallow interrupts. */ }
                    }
                    return super.read(buffer, offset, count);
                }
            };
        }
        @Override public int setTrashed(FilesLogic.FileItem selected, boolean trash, Long expiry) {
            long id = selected.fileId();
            events.add("trash:" + id); var row = rows.get(id);
            put(id, row.displayName(), row.relativePath(), row.sizeBytes(), trash); return 1;
        }
        @Override public int relocate(FilesLogic.FileItem selected, String path, String name, String mime) {
            long id = selected.fileId();
            events.add("relocate:" + id);
            if (ignoreUpdate) return 0;
            var old = rows.get(id);
            rows.put(id, new FilesLogic.FileItem(id, wrongName ? name + ".txt" : name, wrongPath ? "Download/Wrong/" : path,
                    mime, old.sizeBytes() + (wrongSize ? 1 : 0), 1, 2, trashAfter, "external_primary", old.generation() + 1));
            if (missingAfter) rows.remove(id);
            return 1;
        }
        @Override public long insertPending(String path, String name, String mime) {
            events.add("insert"); if (nullInsert) return 0;
            rows.put(100L, new FilesLogic.FileItem(100, name, path, mime, 0, 1, 2, false, "external_primary", 1)); pending = true; return 100;
        }
        @Override public OutputStream output(long id) {
            check(pending, "Write while pending");
            if (nullOutput) return null;
            return new ByteArrayOutputStream() {
                @Override public void write(byte[] buffer, int offset, int count) { if (failOutput) throw new IllegalStateException("WRITE_FAILED"); super.write(buffer, offset, count); }
                @Override public void close() throws IOException {
                    if (editOnClose) rows.put(1L, new FilesLogic.FileItem(1, "source.txt", "Download/",
                            "text/plain", 3, 1, 2, false, "external_primary", 2));
                    if (failClose) throw new IOException("CLOSE_FAILED");
                    copied = toByteArray(); var old = rows.get(id); put(id, old.displayName(), old.relativePath(), copied.length, false);
                }
            };
        }
        @Override public int publish(long id) {
            events.add("publish"); if (failPublish) return 0;
            pending = false; var old = rows.get(id); return relocate(old, old.relativePath(), old.displayName(), old.mimeType());
        }
        @Override public int delete(long id) { check(id == 100, "Never delete source/collision"); deletes++; rows.remove(id); return 1; }
    }
    private static JSONObject args(String action) { return new JSONObject().put("fileId", 1).put("newName", "result.pdf").put("targetPath", "Documents/Work").put("operation", action); }
    private static JSONObject call(Source source, String method, JSONObject args) throws Exception { return FilesStore.call(source, method, args); }
    private static void concurrentCopy() throws Exception {
        Source s = new Source();
        s.put(2, "other.txt", "Download/", 3, false);
        s.copying = new CountDownLatch(1);
        s.release = new CountDownLatch(1);
        JSONObject ticket = FilesStore.dispatch(41, s, "copy", args("copy"));
        try {
            check(ticket.getBoolean("pending") && s.copying.await(2, TimeUnit.SECONDS), "Worker holds a pending row");
            fails("OPERATION_NOT_FOUND", () -> FilesStore.dispatch(42, s, "operation/status", ticket));
            fails("OPERATION_NOT_FOUND", () -> FilesStore.dispatch(42, s, "operation/cancel", ticket));
            fails("OPERATION_BUSY", () -> FilesStore.dispatch(41, s, "copy", args("copy")));
            fails("OPERATION_BUSY", () -> call(s, "rename", args("rename")));
            fails("OPERATION_BUSY", () -> call(s, "move", args("move").put("fileId", 2)));
            var read = CompletableFuture.supplyAsync(() -> {
                try { return call(s, "get", new JSONObject().put("fileId", 2)); }
                catch (Exception error) { throw new CompletionException(error); }
            });
            check(read.get(1, TimeUnit.SECONDS).getLong("fileId") == 2, "Unrelated read during slow copy");
            FilesStore.dispatch(41, s, "operation/cancel", ticket);
        } finally { s.release.countDown(); }
        fails("OPERATION_CANCELLED", () -> {
            for (int i = 0; i < 200; i++) {
                if (!FilesStore.dispatch(41, s, "operation/status", ticket).optBoolean("pending")) break;
                Thread.sleep(10);
            }
        });
        check(!s.events.contains("publish") && s.deletes == 1 && !s.rows.containsKey(100L), "Cancelled copy rolled back");
        call(s, "rename", args("rename"));
        Source edited = new Source(); edited.editOnClose = true;
        fails("FILE_CHANGED_DURING_COPY", () -> call(edited, "copy", args("copy")));
        check(!edited.events.contains("publish") && edited.deletes == 1, "Recheck source generation after flush");
    }

    public static void main(String[] ignored) throws Exception {
        concurrentCopy();
        for (String action : new String[]{"rename", "move", "copy"}) {
            Source s = new Source(); JSONObject input = args(action);
            JSONObject item = call(s, action, input);
            check(item.getString("displayName").equals("result.pdf") && item.getString("relativePath").equals(action.equals("rename") ? "Download/" : "Documents/Work/"), "Exact destination " + action);
            check(item.getLong("sizeBytes") == 3 && !item.getBoolean("isTrashed"), "Verified metadata");
            if (action.equals("copy")) check(item.getLong("fileId") != 1 && item.getLong("sourceFileId") == 1 && Arrays.equals(s.bytes, s.copied) && s.deletes == 0, "Bounded copy returns independent new row");
            else check(!s.rows.get(1L).mimeType().equals("text/plain"), "Changed extension updates MIME");
            s = new Source(); s.put(9, "RESULT.PDF", action.equals("rename") ? "Download/" : "Documents/work/", 2, false);
            final Source collision = s;
            fails("FILE_ALREADY_EXISTS", () -> call(collision, action, input));
            check(s.events.isEmpty(), "Case-insensitive collision rejects before mutation");
            input.put("overwrite", true);
            JSONObject preparation = call(s, "prepare", input);
            check(preparation.getJSONArray("collisions").getJSONObject(0).getLong("fileId") == 9 && preparation.getJSONObject("source").getLong("fileId") == 1, "Preparation captures both exact items");
            input.put("expectedState", preparation.getString("state"));
            call(s, action, input);
            check(s.rows.get(9L).isTrashed() && s.events.get(0).equals("trash:9"), "Overwrite trashes target before finalization");
            Source stale = new Source(); stale.put(9, "result.pdf", action.equals("rename") ? "Download/" : "Documents/Work/", 2, false);
            JSONObject request = args(action).put("overwrite", true);
            request.put("expectedState", call(stale, "prepare", request).getString("state"));
            stale.put(9, "result.pdf", action.equals("rename") ? "Download/" : "Documents/Work/", 4, false);
            fails("FILE_CHANGED_SINCE_APPROVAL", () -> call(stale, action, request));
            check(stale.events.isEmpty(), "Changed target fails before trash");
            Source trashed = new Source(); trashed.put(1, "source.txt", "Download/", 3, true);
            fails("FILE_NOT_FOUND", () -> call(trashed, action, args(action)));
        }
        Source unchanged = new Source();
        call(unchanged, "rename", new JSONObject().put("fileId", 1).put("newName", "source.txt"));
        check(unchanged.events.isEmpty(), "Identical rename idempotent");
        call(unchanged, "rename", new JSONObject().put("fileId", 1).put("newName", "SOURCE.TXT"));
        check(unchanged.rows.get(1L).displayName().equals("SOURCE.TXT") && unchanged.rows.get(1L).mimeType().equals("text/plain"), "Case-only rename preserves matching MIME");
        fails("INVALID_DESTINATION", () -> call(new Source(), "copy", new JSONObject().put("fileId", 1).put("targetPath", "Download/")));
        Source large = new Source(); large.put(1, "source.txt", "Download/", FilesLogic.MAX_COPY_BYTES + 1, false);
        fails("FILE_SIZE_LIMIT", () -> call(large, "copy", args("copy"))); check(large.events.isEmpty() && large.opens == 0, "Oversize rejected before insert/open");
        for (String action : new String[]{"rename", "move", "copy"}) for (int scenario = 0; scenario < 6; scenario++) {
            Source s = new Source(); s.ignoreUpdate = scenario == 0; s.wrongName = scenario == 1; s.wrongPath = scenario == 2;
            s.wrongSize = scenario == 3; s.trashAfter = scenario == 4; s.missingAfter = scenario == 5;
            fails("FILE_UPDATE_NOT_VERIFIED", () -> call(s, action, args(action)));
            if (action.equals("copy")) check(s.deletes == 1 && !s.rows.containsKey(100L), "Failed readback cleans published copy");
        }
        String[] errors = {"FILE_COPY_FAILED", "FILE_COPY_FAILED", "WRITE_FAILED", "CLOSE_FAILED", "FILE_UPDATE_NOT_VERIFIED", "FILE_CHANGED_DURING_COPY", "FILE_CHANGED_DURING_COPY"};
        for (int scenario = 0; scenario < errors.length; scenario++) {
            Source s = new Source(); s.nullInsert = scenario == 0; s.nullOutput = scenario == 1; s.failOutput = scenario == 2;
            s.failClose = scenario == 3; s.failPublish = scenario == 4;
            if (scenario == 5) s.bytes = new byte[2]; if (scenario == 6) s.bytes = new byte[4];
            fails(errors[scenario], () -> call(s, "copy", args("copy")));
            check(s.deletes == (scenario == 0 ? 0 : 1) && s.rows.size() == 1, "Copy failure cleanup: " + scenario);
        }
        Source zero = new Source(); zero.bytes = new byte[0]; zero.put(1, "source.txt", "Download/", 0, false);
        check(call(zero, "copy", args("copy")).getLong("sizeBytes") == 0, "Empty files copy cleanly");
        Source limit = new Source(); limit.bytes = new byte[(int) FilesLogic.MAX_COPY_BYTES]; limit.put(1, "source.txt", "Download/", limit.bytes.length, false);
        check(call(limit, "copy", args("copy")).getLong("sizeBytes") == FilesLogic.MAX_COPY_BYTES, "Exact 64 MiB boundary");
        Source growing = new Source(); growing.bytes = new byte[(int) FilesLogic.MAX_COPY_BYTES + 1]; growing.put(1, "source.txt", "Download/", FilesLogic.MAX_COPY_BYTES, false);
        fails("FILE_SIZE_LIMIT", () -> call(growing, "copy", args("copy"))); check(growing.deletes == 1, "Actual stream bound cleans destination");
        System.out.println("FilesOperationsTest: " + checks + " checks passed");
    }
}
