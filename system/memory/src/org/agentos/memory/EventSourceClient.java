package org.agentos.memory;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.agentos.notebook.LibraryAccess;
import org.json.JSONObject;

/**
 * Publishes this app's first-party proactive events through the Assistant's event-source provider.
 * The Assistant takes this app's identity from Binder and its platform signature; the task service
 * clips the fields, keys and deduplicates them, and routes only to bindings the user created.
 * Serialize healthy publications, but do not let one stuck Binder call block the queue forever.
 */
final class EventSourceClient {
    static final Uri PROVIDER = Uri.parse("content://org.agentos.assistant.event-sources");
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "proactive-event-source");
        thread.setDaemon(true);
        return thread;
    });

    // EventSourceProvider gives the broker ten seconds. A Binder transaction can
    // outlive the caller's wait. Limit concurrency and never retry an uncertain publish.
    private static final ThreadPoolExecutor CALLS = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), task -> {
                Thread thread = new Thread(task, "proactive-event-provider");
                thread.setDaemon(true);
                return thread;
            });
    static { CALLS.allowCoreThreadTimeOut(true); }

    static Bundle await(Callable<Bundle> call, long timeoutMs) throws Exception {
        Future<Bundle> result = CALLS.submit(call);
        try {
            return result.get(timeoutMs, TimeUnit.MILLISECONDS);
        } finally {
            result.cancel(false);
        }
    }

    interface Done { void accept(JSONObject answer); }

    private enum Stage { WAITING, CALLED, GIVEN_UP }

    private EventSourceClient() {}

    /**
     * Completes a local reservation even if the provider is unreachable (empty receipt).
     * @param gate asked when the provider is at hand, immediately before the call
     * @param done receives the answer; an empty one when it is not known whether the event arrived
     * @param cancelled runs instead when the event may no longer be sent
     */
    static void publish(Context context, String source, JSONObject fields, OutgoingGate gate, Done done, Runnable cancelled) {
        Context app = context.getApplicationContext();
        IO.execute(() -> send(app, source, fields, gate, done, cancelled));
    }

    private static void send(Context app, String source, JSONObject fields, OutgoingGate gate, Done done, Runnable cancelled) {
        // Only a step that has not reached the provider may run again. A call that was made is never repeated.
        Runnable again = () -> send(app, source, fields, gate, done, cancelled);
        // This queue also receives notification receipts, so a pending one is waited for in the queue, not on it.
        if (gate.defer(IO, again)) return;
        var stage = new AtomicReference<>(Stage.WAITING);
        var unsent = new AtomicReference<>(OutgoingGate.Verdict.SEND);
        JSONObject answer;
        try {
            Bundle out = await(() -> {
                try (var client = app.getContentResolver().acquireUnstableContentProviderClient(PROVIDER)) {
                    if (client == null) throw new java.io.IOException("SOURCE_UNAVAILABLE");
                    String event = new JSONObject().put("source", source).put("fields", fields).toString();
                    unsent.set(gate.check());
                    if (unsent.get() != OutgoingGate.Verdict.SEND || !stage.compareAndSet(Stage.WAITING, Stage.CALLED)) return null;
                    return client.call("publish", event, null);
                }
            }, 10_000);
            switch (unsent.get()) {
                case LOCKED -> { LibraryAccess.whenReadable(app, IO, again); return; }
                case CANCELLED -> { if (cancelled != null) cancelled.run(); return; }
                case SEND -> { }
            }
            answer = new JSONObject(out == null ? "{}" : out.getString("result", "{}"));
            if (!answer.optBoolean("ok")) Log.w("TakuMemory", "Proactive event not published: " + answer.optString("code", "SOURCE_UNAVAILABLE"));
        } catch (Exception unavailable) {
            // Too late for a call that is still waiting its turn. One already made may yet arrive.
            stage.compareAndSet(Stage.WAITING, Stage.GIVEN_UP);
            answer = new JSONObject();
            Log.w("TakuMemory", "Proactive event provider unavailable: " + LibraryAccess.code(unavailable));
        }
        if (done != null) done.accept(answer);
    }
}
