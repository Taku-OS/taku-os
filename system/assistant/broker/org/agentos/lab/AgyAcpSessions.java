package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONObject;

/**
 * Which runtime owns each Taku conversation, and for each ACP driver the bound native
 * session id. The default applies only at creation. An explicit switch retains the native ACP binding
 * and Codex thread ID and commits the owner and handoff cursor in a single atomic save.
 * Conversations missing here are Codex conversations (everything created before this file existed).
 *
 * <p>Fail-closed. When the file exists but cannot be read (I/O error, damaged JSON, wrong version,
 * over {@link #MAX_BYTES}, malformed record or unknown runtime), {@link #runtime} throws
 * {@code AGY_SESSIONS_UNREADABLE}, so an agy conversation is never handed to another provider. The
 * damaged file is left in place for recovery; nothing is written over it. A write that would grow the
 * file past the limit is refused ({@code AGY_SESSIONS_FULL}) instead of producing a file that could
 * not be read back. At about 160 bytes per conversation the limit holds roughly 100,000 of them.
 *
 * <p>Concurrency. Readers (every routed call) take no lock: they read an immutable snapshot published
 * through a volatile field. Writers serialize on their own lock and fsync outside any lock a reader
 * waits for, then publish the new snapshot.
 *
 * <p>File: {@code {"version":1,"threads":{"<uuid>":{"runtime":"agy_acp","acpSessionId":"…",
 * "createdAt":…,"updatedAt":…[,"removed":"archive|delete"]}}}}, owner-only, replaced atomically
 * (temp + fsync + rename). It holds identifiers only: never prompts, replies or credentials.
 *
 * <p>Removal. The shared removal store ({@link SessionRemovalRuntime}) marks a conversation
 * {@code removed} when it archives or deletes it ({@link #markRemoved}); a deleted conversation's record
 * is then dropped when the removal completes ({@link #forget}), so the file does not only grow.
 */
final class AgyAcpSessions implements AgyAcpRuntime.Bindings {
    static final String CODEX = "codex";
    static boolean isAcp(String runtime) { return RuntimeRegistry.BUILTINS.acp(runtime); }
    boolean acp(String thread) throws IOException { return registry.acp(runtime(thread)); }
    static final String AGY = AgyAcpPolicy.DIRECT_MODE;
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private final RuntimeRegistry registry;
    private final File file;
    private final int maxBytes;
    /** The last read or written content. Never mutated once published. */
    private volatile JSONObject snapshot;
    private final Object loading = new Object(), writing = new Object();
    /**
     * The shared removal store's fence ({@link SessionRemovalRuntime#pending}): true from the moment an
     * archive or delete of a conversation is accepted, before this file is marked.
     */
    private volatile java.util.function.Predicate<String> removalPending = thread -> false;

    void removalFence(java.util.function.Predicate<String> pending) { removalPending = pending == null ? thread -> false : pending; }

    AgyAcpSessions(File file) { this(file, MAX_BYTES); }
    /** Tests use a small limit. */
    AgyAcpSessions(File file, int maxBytes) { this(file, maxBytes, RuntimeRegistry.BUILTINS); }
    AgyAcpSessions(File file, int maxBytes, RuntimeRegistry registry) {
        this.file = file;
        this.maxBytes = maxBytes;
        this.registry = registry;
    }

    static boolean validThread(String thread) { return thread != null && thread.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"); }

    /**
     * The registered runtime, or {@code codex} for an unregistered conversation.
     * Throws {@code AGY_SESSIONS_UNREADABLE} when ownership cannot be read: never guesses.
     */
    String runtime(String thread) throws IOException {
        if (!validThread(thread)) return CODEX;
        JSONObject entry = threads().optJSONObject(thread);
        return entry == null ? CODEX : entry.optString("runtime");
    }

    boolean agy(String thread) throws IOException { return AGY.equals(runtime(thread)); }

    boolean shared(String thread) throws IOException {
        JSONObject e = threads().optJSONObject(thread);
        return e != null && e.optBoolean("shared");
    }

    JSONObject selection(String thread) throws Exception {
        JSONObject entry = threads().optJSONObject(thread);
        // Read owner and revision from the same immutable snapshot.
        String owner = entry == null ? CODEX : entry.getString("runtime");
        return new JSONObject().put("threadId", thread).put("runtime", owner).put("runtimeName", registry.require(owner).name)
                .put("revision", entry == null ? "0" : entry.optString("revision", "0"));
    }

    JSONObject select(String thread, String target, String revision, String model, String lastTurn) throws Exception {
        if (!validThread(thread)) throw new IOException("INVALID_THREAD_ID");
        RuntimeAdapter driver = registry.require(target);
        synchronized (writing) {
            if (removalPending.test(thread) || !removal(thread).isEmpty()) throw new IOException("THREAD_REMOVED");
            JSONObject current = selection(thread);
            if (!revision.equals(current.getString("revision"))) throw new IOException("RUNTIME_CHANGED");
            String prior = current.getString("runtime");
            if (prior.equals(target)) return current;
            JSONObject all = new JSONObject(load().toString());
            JSONObject rows = all.getJSONObject("threads");
            JSONObject row = rows.optJSONObject(thread);
            if (row == null) {
                row = new JSONObject().put("createdAt", System.currentTimeMillis()).put("acpSessionId", "");
                rows.put(thread, row);
            }
            // Switching twice before a successful turn must not credit the skipped engine with history.
            if (!row.optBoolean("pendingRecap")) row.put("seen_" + prior, lastTurn);
            boolean pending = !lastTurn.isEmpty() && !lastTurn.equals(row.optString("seen_" + target));
            row.put("shared", true).put("runtime", target).put("pendingRecap", pending)
                    .put("revision", java.util.UUID.randomUUID().toString()).put("updatedAt", System.currentTimeMillis());
            if (driver.usesCatalog()) row.put(driver.modelField, model);
            save(all);
            return selection(thread);
        }
    }

    boolean needsRecap(String thread) throws IOException {
        JSONObject row = threads().optJSONObject(thread);
        return row != null && row.optBoolean("pendingRecap");
    }

    String cursor(String thread) throws IOException {
        JSONObject row = threads().optJSONObject(thread);
        return row == null ? "" : row.optString("seen_" + row.optString("runtime"));
    }

    String model(String thread) throws IOException {
        JSONObject row = threads().optJSONObject(thread);
        if (row == null) return "";
        RuntimeAdapter driver = registry.require(row.optString("runtime"));
        return driver.usesCatalog() ? row.optString(driver.modelField) : "";
    }

    void delivered(String thread, String owner) throws Exception {
        synchronized (writing) {
            if (!needsRecap(thread) || !owner.equals(runtime(thread))) return;
            JSONObject all = new JSONObject(load().toString());
            all.getJSONObject("threads").getJSONObject(thread).put("pendingRecap", false);
            save(all);
        }
    }

    /** Records a new agy conversation. Refuses to re-own a thread already registered. */
    void registerAgy(String thread) throws Exception {
        if (!validThread(thread)) throw new IOException("INVALID_THREAD_ID");
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            JSONObject threads = all.getJSONObject("threads");
            if (threads.has(thread)) throw new IOException("THREAD_ALREADY_BOUND");
            long now = System.currentTimeMillis();
            threads.put(thread, new JSONObject().put("runtime", AGY).put("acpSessionId", "").put("createdAt", now).put("updatedAt", now));
            save(all);
        }
    }

    /** Bind native session IDs to the specific driver, including removal and late replies. */
    AgyAcpRuntime.Bindings forDriver(String driver) {
        if (!registry.acp(driver)) throw new IllegalArgumentException("INVALID_RUNTIME");
        return new AgyAcpRuntime.Bindings() {
            public String acpSession(String thread) throws Exception {
                JSONObject entry = threads().optJSONObject(thread);
                return entry == null ? "" : entry.optString(sessionKey(driver));
            }
            public void bindAcpSession(String thread, String session) throws Exception { bind(thread, driver, session); }
            public boolean removed(String thread) {
                try { return AgyAcpSessions.this.removed(thread) || !driver.equals(runtime(thread)); }
                catch (IOException unavailable) { return true; }
            }
        };
    }

    private String sessionKey(String driver) throws IOException { return registry.require(driver).sessionField; }

    @Override
    public String acpSession(String thread) throws Exception {
        JSONObject entry = threads().optJSONObject(thread);
        return entry == null ? "" : entry.optString("acpSessionId");
    }

    @Override
    public void bindAcpSession(String thread, String session) throws Exception { bind(thread, AGY, session); }
    private void bind(String thread, String driver, String session) throws Exception {
        if (session == null || session.isEmpty() || session.length() > 256) throw new IOException("INVALID_ACP_SESSION");
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            JSONObject entry = all.getJSONObject("threads").optJSONObject(thread);
            if (entry == null || !driver.equals(entry.optString("runtime"))) throw new IOException("THREAD_NOT_AGY");
            // Removal fence: an open that finishes after the archive/delete began never rebinds the conversation.
            if (!entry.optString("removed").isEmpty() || removalPending.test(thread)) throw new IOException("THREAD_REMOVED");
            entry.put(sessionKey(driver), session).put("updatedAt", System.currentTimeMillis());
            save(all);
        }
    }

    /**
     * The removal fence for the agy lane: true while [thread]'s archive/delete is pending in the shared
     * store, once it is marked here, or when it is not (any longer) an agy conversation. Unreadable
     * ownership counts as removed (fail closed).
     */
    @Override
    public boolean removed(String thread) {
        if (!validThread(thread) || removalPending.test(thread)) return true;
        try {
            JSONObject entry = threads().optJSONObject(thread);
            return entry == null || !registry.acp(entry.optString("runtime")) || !entry.optString("removed").isEmpty();
        } catch (IOException unreadable) {
            return true;
        }
    }

    /** {@code archive} or {@code delete} once the removal store reached [thread]; empty otherwise (or not agy). */
    String removal(String thread) throws IOException {
        if (!validThread(thread)) return "";
        JSONObject entry = threads().optJSONObject(thread);
        return entry == null ? "" : entry.optString("removed");
    }

    /** Records that [thread] was archived or deleted. A deletion is final; archiving a deleted one keeps it deleted. */
    void markRemoved(String thread, String target) throws Exception {
        if (!"archive".equals(target) && !"delete".equals(target)) throw new IOException("INVALID_REMOVAL");
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            JSONObject entry = all.getJSONObject("threads").optJSONObject(thread);
            if (entry == null || (!AGY.equals(entry.optString("runtime")) && !entry.optBoolean("shared"))) throw new IOException("THREAD_NOT_AGY");
            if ("delete".equals(entry.optString("removed")) || target.equals(entry.optString("removed"))) return;
            entry.put("removed", target).put("updatedAt", System.currentTimeMillis());
            save(all);
        }
    }

    /** Removes [thread]'s record (the conversation itself was deleted). */
    void forget(String thread) throws Exception {
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            if (all.getJSONObject("threads").remove(thread) != null) save(all);
        }
    }

    List<String> agyThreads() throws Exception {
        List<String> ids = new ArrayList<>();
        JSONObject threads = threads();
        for (Iterator<String> it = threads.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject entry = threads.optJSONObject(id);
            if (entry != null && registry.acp(entry.optString("runtime")) && entry.optString("removed").isEmpty()) ids.add(id);
        }
        return ids;
    }

    /** Present in every loaded snapshot ({@link #load} validates it). */
    private JSONObject threads() throws IOException { return load().optJSONObject("threads"); }

    /** The current content; read from disk once. A failure is not cached, so a repaired file is picked up. */
    private JSONObject load() throws IOException {
        JSONObject current = snapshot;
        if (current != null) return current;
        synchronized (loading) {
            if (snapshot != null) return snapshot;
            JSONObject value;
            if (!file.exists()) value = empty();
            else {
                try {
                    if (!file.isFile() || file.length() > maxBytes) throw new IOException("too large or not a file");
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (FileInputStream in = new FileInputStream(file)) {
                        byte[] buffer = new byte[8192];
                        int n;
                        while ((n = in.read(buffer)) > 0) { out.write(buffer, 0, n); if (out.size() > maxBytes) throw new IOException("too large"); }
                    }
                    value = new JSONObject(out.toString("UTF-8"));
                    if (value.optInt("version") != 1 || value.optJSONObject("threads") == null) throw new IOException("invalid");
                    validRecords(value.getJSONObject("threads"));
                } catch (Exception unreadable) {
                    System.err.println("agy conversation bindings unreadable: " + unreadable.getClass().getSimpleName());
                    throw new IOException("AGY_SESSIONS_UNREADABLE");
                }
            }
            snapshot = value;
            return value;
        }
    }

    /**
     * Every record needs a valid thread ID, a registered owner and bounded native session IDs.
     * One damaged record makes the whole file unreadable rather than letting it read as {@code codex}.
     */
    private void validRecords(JSONObject threads) throws IOException {
        for (Iterator<String> it = threads.keys(); it.hasNext(); ) {
            String id = it.next();
            Object entry = threads.opt(id);
            if (!validThread(id) || !(entry instanceof JSONObject)) throw new IOException("invalid record");
            JSONObject record = (JSONObject) entry;
            Object runtime = record.opt("runtime");
            if (!(runtime instanceof String) || !registry.contains((String) runtime)) throw new IOException("invalid runtime");
            for (RuntimeAdapter driver : registry.adapters) {
                if (!driver.acp()) continue;
                Object session = record.opt(driver.sessionField);
                if (session != null && (!(session instanceof String) || ((String) session).length() > 256))
                    throw new IOException("invalid session");
            }
            if (record.has("shared") && (!Boolean.TRUE.equals(record.opt("shared"))
                    || !validThread(record.optString("revision")) || !(record.opt("pendingRecap") instanceof Boolean)))
                throw new IOException("invalid runtime transition");
            Object removed = record.opt("removed");
            if (removed != null && !"archive".equals(removed) && !"delete".equals(removed)) throw new IOException("invalid removal");
        }
    }

    private static JSONObject empty() throws IOException {
        try { return new JSONObject().put("version", 1).put("threads", new JSONObject()); }
        catch (Exception impossible) { throw new IOException("AGY_SESSIONS_UNREADABLE"); }
    }

    /** Called with {@link #writing} held. Readers keep the previous snapshot until the rename is done. */
    private void save(JSONObject value) throws Exception {
        byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) throw new IOException("AGY_SESSIONS_FULL");
        File directory = file.getParentFile();
        if (directory != null && !directory.isDirectory() && !directory.mkdirs()) throw new IOException("AGY_SESSIONS_UNWRITABLE");
        File temporary = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(bytes);
            out.getFD().sync();
        }
        temporary.setReadable(false, false);
        temporary.setReadable(true, true);
        temporary.setWritable(false, false);
        temporary.setWritable(true, true);
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        snapshot = value;
    }
}
