package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;

/**
 * Turns bus wakes into ordinary TaskBroker jobs in the existing single queue: a task directory with
 * `request.json`, `state.json` and, once it may run, the `ready` marker. Every step is idempotent, so a
 * wake left half-created by a crash is completed on restart with the same task ID.
 *
 * <p>A proposal is a job without `ready`: TaskBroker never runs it until the user confirms. The request
 * carries only IDs (binding, events); payloads stay in the owner-only bus store and reach the model
 * through the Harness context.
 */
final class ProactiveEventJobs {
    static final String FOREGROUND = "Taku Events";
    static final String QUEUED = "Event wake queued; awaiting execution.";
    static final String PROPOSED = "An event wants to start a turn in this conversation. Confirm or decline it before anything runs.";
    static final String DECLINED = "Event proposal declined. Nothing was run.";
    static final String SNOOZED = "Event proposal snoozed until %s. It will ask again then; nothing runs before you confirm.";
    final File tasks;
    interface Notifier { void dispatch(String taskId) throws Exception; }
    private final Notifier notify;
    private long last;

    ProactiveEventJobs(File tasks, Notifier notify) {
        this.tasks = tasks;
        this.notify = notify;
    }

    /** Reserve a fresh task directory named like every other TaskBroker task (a millisecond clock value). */
    synchronized String allocate(long now) throws IOException {
        long candidate = Math.max(now, last + 1);
        for (int attempt = 0; attempt < 10_000; attempt++, candidate++) {
            File directory = new File(tasks, Long.toString(candidate));
            if (directory.exists()) continue;
            if (!directory.mkdirs()) continue;
            last = candidate;
            return Long.toString(candidate);
        }
        throw new IOException("Could not create a task in the existing queue");
    }

    static String permission(JSONObject wake) throws Exception {
        String mode = wake.optString("permissionMode", wake.getJSONObject("binding").optString("permissionMode", "readOnly"));
        return ProactiveEventBus.PERMISSION_MODES.contains(mode) ? mode : "readOnly";
    }

    /** Adjusts a wake's task record before it is written ({@link FeedAgent} for its own conversation). */
    interface RequestHook {
        void adjust(JSONObject wake, JSONObject request) throws Exception;
    }

    static volatile RequestHook requestHook;

    /** Hands a prepared job to the task queue. The broker refuses one whose conversation is on its way out; the wake is retried until it is purged. */
    interface Publisher { void publish(File directory, String thread) throws Exception; }

    static volatile Publisher publisher = (directory, thread) -> write(new File(directory, "ready"), "1");

    static JSONObject request(JSONObject wake, long now) throws Exception {
        JSONObject binding = wake.getJSONObject("binding");
        String permission = permission(wake);
        JSONObject request = new JSONObject().put("id", wake.getString("taskId")).put("prompt", ProactiveEventContext.wakePrompt(wake, permission))
                .put("foreground", FOREGROUND).put("screenshot", "").put("createdAt", now)
                .put("conversationId", wake.getString("threadId")).put("permissionMode", permission)
                .put("eventWake", new JSONObject().put("taskId", wake.getString("taskId")).put("kind", wake.getString("kind"))
                        .put("bindingId", binding.getString("id")).put("source", binding.getString("source"))
                        .put("matchKey", binding.getString("matchKey")).put("cadence", binding.getString("cadence"))
                        .put("eventIds", wake.getJSONArray("eventIds")));
        // A wake of the automatic reminders conversation gets its own prompt and a cheaper model.
        RequestHook hook = requestHook;
        if (hook != null) hook.adjust(wake, request);
        return request;
    }

    void notifyUser(String taskId) throws Exception { notify.dispatch(taskId); }

    /** Write the task files before the bus commits the proposal and its notification marker. */
    void materialize(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        if (!request.isFile()) write(request, request(wake, now).toString());
        JSONObject saved = new JSONObject(read(request));
        boolean auto = wake.getString("kind").equals("wake");
        if (!new File(directory, "state.json").isFile()) state(directory, saved, auto ? "queued" : "needs_user", auto ? QUEUED : proposalMessage(wake));
        // TaskBroker announces a queued job itself when it starts; only a proposal needs the user now.
        if (auto) {
            if (!new File(directory, "ready").exists()) publisher.publish(directory, saved.getString("conversationId"));
        }
    }

    /** Show the user's binding label on the confirmation card/notification without interpreting event data. */
    static String proposalMessage(JSONObject wake) {
        JSONObject binding = wake.optJSONObject("binding");
        String label = binding != null && "user".equals(binding.optString("createdBy")) ? binding.optString("label") : "";
        return label.isEmpty() ? PROPOSED : label + "\n" + PROPOSED;
    }

    /** The user confirmed a proposal: apply the permission they chose and let TaskBroker run it. */
    void confirmed(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        String permission = permission(wake);
        saved.put("permissionMode", permission).put("prompt", ProactiveEventContext.wakePrompt(wake, permission)).put("confirmedAt", now);
        write(request, saved.toString());
        state(directory, saved, "queued", QUEUED);
        publisher.publish(directory, saved.getString("conversationId"));
    }

    void declined(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        state(directory, saved, "cancelled", DECLINED);
        write(new File(directory, "done"), "declined");
    }

    /** The user snoozed a proposal: the job keeps waiting without `ready`, and says until when. */
    void snoozed(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        long until = wake.getLong("snoozeUntil");
        state(directory, saved, "needs_user", String.format(SNOOZED, java.time.Instant.ofEpochMilli(until)), until);
    }

    /** A snoozed proposal's time came: it asks the user again exactly like a new proposal. */
    boolean resurfaced(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        if (new File(directory, "ready").exists() || new File(directory, "done").exists()) return false;
        state(directory, saved, "needs_user", proposalMessage(wake));
        return true;
    }

    /** The job's terminal marker, or null while it has not finished. */
    String outcome(String taskId) throws Exception {
        File done = new File(directory(taskId), "done");
        return done.isFile() ? read(done).trim() : null;
    }

    private File directory(String taskId) throws IOException {
        if (!taskId.matches("[0-9]{1,19}")) throw new IOException("Invalid task ID");
        File directory = new File(tasks, taskId);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Could not create a task in the existing queue");
        return directory;
    }

    private static void state(File directory, JSONObject request, String state, String message) throws Exception {
        state(directory, request, state, message, 0);
    }

    private static void state(File directory, JSONObject request, String state, String message, long snoozeUntil) throws Exception {
        JSONObject record = new JSONObject().put("id", request.getString("id")).put("state", state)
                .put("prompt", request.getString("prompt")).put("message", message).put("updatedAt", System.currentTimeMillis());
        if (snoozeUntil > 0) record.put("snoozeUntil", snoozeUntil);
        write(new File(directory, "state.json"), record.toString());
    }

    static String read(File file) throws IOException {
        if (file.length() > 2_097_152) throw new IOException("record too large");
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** Same durability and visibility as TaskBroker.write: the Assistant app reads task records. */
    static void write(File file, String text) throws IOException {
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) throw new IOException("atomic write failed");
        file.setReadable(true, false);
    }
}
