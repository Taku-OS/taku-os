package org.agentos.assistant;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Which model requests carry the user's screen while Jev is switched off or given another group. */
public final class JevScreenSendTest {
    private static Context context;
    private static HostBroker broker;
    private static File files;

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void same(Object expected, Object actual) { check(expected.equals(actual), "expected " + expected + ", got " + actual); }

    /** A phone with Jev on and bound to group/mine. */
    private static void phone() throws Exception {
        context = new Context(files);
        broker = new HostBroker().install();
        Bitmap.whileEncodingForModel = Bitmap.whileEncodingForTask = () -> {};
        Settings.Global.values.put("taku_system_ai_config", new JSONObject()
                .put("scenes", new JSONObject().put("jev", "group/mine")).put("groups", new JSONArray()).toString());
        JevSettings.INSTANCE.saveEnabled(context, true);
    }

    private static final HostBroker.Hook[] CHANGES = {
        () -> JevSettings.INSTANCE.saveEnabled(context, false),
        () -> SceneRoutes.bind(context, "jev", "group/other", true),
    };

    private interface Analysis { void start(AgentRepository repository, AgentRepository.Callback<JevScreenDecision> callback); }
    /** The suggestion, or null when the analysis failed. */
    private static JevScreenDecision analyze(Analysis analysis) throws Exception {
        CompletableFuture<JevScreenDecision> result = new CompletableFuture<>();
        try (AgentRepository repository = new AgentRepository(context)) {
            analysis.start(repository, new AgentRepository.Callback<>() {
                @Override public void ready(JevScreenDecision value) { result.complete(value); }
                @Override public void failed(String message) { result.complete(null); }
            });
            return result.get(20, TimeUnit.SECONDS);
        }
    }
    private static JevScreenDecision byJev() throws Exception {
        long now = android.os.SystemClock.elapsedRealtime();
        return analyze((repository, callback) -> repository.analyzeJev(new Bitmap(), "Chat", now, callback));
    }
    private static JevScreenDecision byUser() throws Exception {
        long now = android.os.SystemClock.elapsedRealtime();
        return analyze((repository, callback) -> repository.analyzeScreen(new Bitmap(), "Chat", now, callback));
    }

    private static void suggestions() throws Exception {
        phone();
        JevScreenDecision suggested = byJev();
        check(suggested != null && suggested.actionable, "Jev on: the screen gets a suggestion");
        same("group/mine", suggested.receipt.getString("gateModel"));
        same(2, broker.screenshots());
        // The group is absent from the catalog; the screen is neither checked against it nor waits for it.
        same(0, broker.count("decision/models"));

        for (HostBroker.Hook change : CHANGES) {
            // While the screenshot for Jev is encoded.
            phone();
            Bitmap.whileEncodingForModel = () -> run(change);
            check(byJev() == null, "no suggestion");
            same(0, broker.screenshots());
            // While Jev decides, and while the app registers for the image model: Jev has seen the screen, the image model has not.
            for (String operation : new String[] {"decision/decide", "systemAi/register"}) {
                phone();
                broker.during(operation, change);
                check(byJev() == null, "no suggestion");
                same(1, broker.screenshots());
                same(0, broker.count("systemAi/generate"));
            }
            // While the screenshot for the image model is encoded.
            phone();
            int[] encoded = {0};
            Bitmap.whileEncodingForModel = () -> { if (++encoded[0] == 2) run(change); };
            check(byJev() == null, "no suggestion");
            same(1, broker.screenshots());
            // While the connection that would carry the screenshot, to Jev and then to the image model, waits to be accepted.
            for (String before : new String[] {"", "systemAi/register"}) {
                phone();
                LocalSocket.acceptMs = 50;
                long[] writtenAtChange = {-1};
                LocalSocket.whileConnecting = () -> {
                    if (writtenAtChange[0] >= 0 || !before.isEmpty() && broker.count(before) == 0) return;
                    writtenAtChange[0] = LocalSocket.bytesWritten.get();
                    run(change);
                };
                check(byJev() == null, "no suggestion");
                same(writtenAtChange[0], LocalSocket.bytesWritten.get());
                same(before.isEmpty() ? 0 : 1, broker.screenshots());
                same(0, LocalSocket.openSockets());
            }
            // While the image model answers: what it suggested is dropped.
            phone();
            broker.during("systemAi/generate", change);
            check(byJev() == null, "no suggestion");
        }
        // Jev off, or on without a group, sends nothing at all.
        for (HostBroker.Hook off : new HostBroker.Hook[] {CHANGES[0],
                () -> Settings.Global.values.put("taku_system_ai_config", "{\"scenes\":{},\"groups\":[]}")}) {
            phone();
            off.run();
            check(byJev() == null && broker.received.isEmpty(), "nothing is sent: " + broker.received);
        }
        // What the user asks for does not depend on Jev.
        phone();
        broker.during("systemAi/register", CHANGES[0]);
        check(byUser() != null && broker.screenshots() == 1, "the user's own request");
        phone();
        LocalSocket.whileConnecting = () -> run(CHANGES[0]);
        check(byUser() != null && broker.screenshots() == 1, "the user's own request, with Jev switched off while connecting");
    }

    /** Accepts [decision] as the overlay does, and returns the task's state once it was published or refused. */
    private static JSONObject accept(JevScreenDecision decision) throws Exception {
        String id = UUID.randomUUID().toString();
        CompletableFuture<Void> accepted = new CompletableFuture<>();
        new Handler(Looper.getMainLooper()).post(() -> {
            try { BackgroundScreenTasks.enqueue(context, id, decision); accepted.complete(null); }
            catch (Exception failure) { accepted.completeExceptionally(failure); }
        });
        accepted.get(20, TimeUnit.SECONDS);
        for (int waited = 0; waited < 400; waited++) {
            JSONObject status = BackgroundScreenTasks.status(context, id);
            String task = status.getString("taskId");
            if (status.getString("state").equals("failed")
                    || !task.isEmpty() && new File(new File(TaskRuntime.TASKS, task), "ready").isFile()) return status;
            Thread.sleep(25);
        }
        throw new AssertionError("the task was neither published nor refused");
    }
    private static String tasks() { String[] names = TaskRuntime.TASKS.list(); Arrays.sort(names); return String.join(" ", names); }
    private static String latest() throws Exception { return Files.readString(new File(TaskRuntime.ROOT, "latest.id").toPath()); }

    private static void backgroundTasks() throws Exception {
        phone();
        JSONObject published = accept(byJev());
        same("running", published.getString("state"));
        same(published.getString("taskId"), latest());

        String tasks = tasks(), latest = latest();
        for (HostBroker.Hook change : CHANGES) {
            // Before the task is prepared, while its conversation is created, and at the last moment: while its files are written.
            for (String moment : new String[] {"systemAi/resolve", "rpc/thread/start", "files"}) {
                phone();
                JevScreenDecision suggestion = byJev();
                if (moment.equals("files")) Bitmap.whileEncodingForTask = () -> run(change);
                else broker.during(moment, change);
                JSONObject refused = accept(suggestion);
                same("failed", refused.getString("state"));
                same("Jev settings changed", refused.getString("result"));
                same("", refused.getString("taskId"));
                same(tasks, tasks());
                same(latest, latest());
            }
        }
        // The user's own request is published whatever happens to Jev.
        phone();
        JevScreenDecision own = byUser();
        broker.during("rpc/thread/start", CHANGES[0]);
        JSONObject kept = accept(own);
        same("running", kept.getString("state"));
        same(kept.getString("taskId"), latest());
    }

    /** A task refused for any other reason may be named by a receipt already, so it stays for its owner to audit. */
    private static void refusedAfterRecording() throws Exception {
        String latest = latest();
        String[] id = {""};
        try {
            TaskRequests.submit("Prepare a ride", "Test", null, HostBroker.THREAD, new JSONObject(), task -> { id[0] = task; throw new java.io.IOException("SAVE_FAILED"); });
            throw new AssertionError("expected SAVE_FAILED");
        } catch (java.io.IOException failed) { same("SAVE_FAILED", failed.getMessage()); }
        File directory = new File(TaskRuntime.TASKS, id[0]);
        check(new File(directory, "request.json").isFile() && !new File(directory, "ready").exists(), "unpublished, with its request");
        same(latest, latest());
    }

    /** The broker decides whether a conversation still takes a task; its answer may be lost, its decision is not. */
    private static void refusedByTheBroker() throws Exception {
        String[] id = {""};
        phone();
        broker.publishRefusal = "THREAD_UNAVAILABLE";
        try {
            TaskRequests.submit("Prepare a ride", "Test", null, HostBroker.THREAD, new JSONObject(), task -> id[0] = task);
            throw new AssertionError("expected a refusal");
        } catch (TaskRequests.Refused refused) { same("THREAD_UNAVAILABLE", refused.getCode()); }
        File directory = new File(TaskRuntime.TASKS, id[0]);
        check(!new File(directory, "ready").exists(), "a refused task never runs");
        same("failed", new JSONObject(Files.readString(new File(directory, "state.json").toPath())).getString("state"));

        phone();
        broker.during("publishTask/", () -> { throw new java.io.IOException("the answer is lost"); });
        String published = TaskRequests.submit("Prepare a ride", "Test", null, HostBroker.THREAD, new JSONObject(), null);
        check(new File(new File(TaskRuntime.TASKS, published), "ready").isFile(), "a task the broker let in is sent, whatever became of the answer");
    }

    /** This app is updated without the image, so its broker may not know publishTask. */
    private static void publishedToAnOlderBroker() throws Exception {
        phone();
        broker.older = true;
        String task = TaskRequests.submit("Prepare a ride", "Test", null, HostBroker.THREAD, new JSONObject(), null);
        File directory = new File(TaskRuntime.TASKS, task);
        check(new File(directory, "ready").isFile(), "an older broker takes the file");
        same("queued", new JSONObject(Files.readString(new File(directory, "state.json").toPath())).getString("state"));
        same(1, broker.count("publishTask/"));

        // Any other failure says nothing about the broker's age, and the task may not be let in behind its back.
        for (String answer : new String[] {"", "{\"ok\":false,\"message\":\"TASK_THREAD_MISMATCH\"}"}) {
            phone();
            LocalSocket.broker = request -> answer;
            String[] id = {""};
            boolean failed = false;
            try { TaskRequests.submit("Prepare a ride", "Test", null, HostBroker.THREAD, new JSONObject(), prepared -> id[0] = prepared); }
            catch (Exception unknown) { failed = !(unknown instanceof TaskRequests.Refused); }
            check(failed && !new File(new File(TaskRuntime.TASKS, id[0]), "ready").exists(), "not published after: " + answer);
        }
    }

    private static void run(HostBroker.Hook change) {
        try { change.run(); } catch (Exception failure) { throw new AssertionError(failure); }
    }

    public static void main(String[] args) throws Exception {
        files = Files.createTempDirectory("taku-jev-screen-").toFile();
        suggestions();
        backgroundTasks();
        refusedAfterRecording();
        refusedByTheBroker();
        publishedToAnOlderBroker();
        System.out.println("PASS JevScreenSendTest: no screenshot after Jev is off or rebound, the user's own requests, refused tasks leave nothing");
        System.exit(0); // The client's idle threads outlive the test.
    }
}
