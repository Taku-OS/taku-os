package org.agentos.proactivity;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Publishes this app's first-party proactive events through the Assistant's event-source provider.
 * The Assistant takes this app's identity from Binder and its platform signature; the task service
 * clips the fields, keys and deduplicates them, and routes only to bindings the user created.
 * Calls run on one background thread and never throw into the caller.
 */
final class EventSourceClient {
    static final Uri PROVIDER = Uri.parse("content://org.agentos.assistant.event-sources");
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "proactive-event-source");
        thread.setDaemon(true);
        return thread;
    });

    interface Done { void accept(JSONObject answer); }

    private EventSourceClient() {}

    /** Optional, metadata-only handoff. Presentation and withdrawal remain owned by the host. */
    static void personalReceipt(Context context, JSONObject receipt, boolean accepted) throws org.json.JSONException {
        var reference=new JSONObject().put("candidateId",receipt.getString("candidateId"))
                .put("observerId",receipt.getString("observerId")).put("policyRevision",receipt.getLong("policyRevision"))
                .put(accepted?"acceptedAt":"publishedAt",System.currentTimeMillis());
        IO.execute(()->{
            try {
                var reply=context.getContentResolver().call(PROVIDER,accepted?"personalChoice":"personalOffer",reference.toString(),null);
                if(reply==null || !new JSONObject(reply.getString("result","{}")).optBoolean("ok"))
                    Log.w("TakuProactivity","Personal receipt was not enqueued");
            }
            catch(Exception unavailable) { Log.d("TakuProactivity","Optional personal receipts unavailable"); }
        });
    }

    static void publish(Context context, String source, JSONObject fields) { publish(context, source, fields, null); }

    /** {@code done} receives the provider's answer ({@code ok}, {@code result} or {@code code}); never on failure to reach it. */
    static void publish(Context context, String source, JSONObject fields, Done done) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            try {
                Bundle out = app.getContentResolver().call(PROVIDER, "publish",
                        new JSONObject().put("source", source).put("fields", fields).toString(), null);
                JSONObject answer = new JSONObject(out == null ? "{}" : out.getString("result", "{}"));
                if (!answer.optBoolean("ok")) Log.w("TakuProactivity", "Proactive event not published: " + answer.optString("code", "SOURCE_UNAVAILABLE"));
                if (done != null) done.accept(answer);
            } catch (Exception unavailable) {
                Log.w("TakuProactivity", "Proactive event provider unavailable: " + unavailable.getMessage());
            }
        });
    }
}
