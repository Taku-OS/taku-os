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

    private EventSourceClient() {}

    static void publish(Context context, String source, JSONObject fields) { publish(context, source, fields, null); }

    /** Complete a local reservation even if the provider is unreachable (empty receipt). */
    static void publish(Context context, String source, JSONObject fields, Done done) {
        publish(context,source,fields,done,null,()->true);
    }

    static void publish(Context context, String source, JSONObject fields, Done done,
                        Proactive.Capture capture, java.util.function.BooleanSupplier allowed) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            JSONObject answer;
            try {
                Bundle out = await(() -> {
                    // The same queue receives notification receipts. Defer only
                    // before the provider call so a sent event is never retried.
                    if(capture!=null && capture.defer(IO,()->publish(app,source,fields,done,capture,allowed)))return null;
                    if(!allowed.getAsBoolean())return null;
                    try(var client=app.getContentResolver().acquireUnstableContentProviderClient(PROVIDER)){
                        if(client==null)throw new java.io.IOException("SOURCE_UNAVAILABLE");
                        return client.call("publish",new JSONObject().put("source", source).put("fields", fields).toString(),null);
                    }
                }, 10_000);
                if(out==null && capture!=null)return;
                answer = new JSONObject(out == null ? "{}" : out.getString("result", "{}"));
                if (!answer.optBoolean("ok")) Log.w("TakuMemory", "Proactive event not published: " + answer.optString("code", "SOURCE_UNAVAILABLE"));
            } catch (Exception unavailable) {
                answer = new JSONObject();
                Log.w("TakuMemory", "Proactive event provider unavailable: " + org.agentos.notebook.LibraryAccess.code(unavailable));
            }
            if (done != null) done.accept(answer);
        });
    }
}
