package org.agentos.lab;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import java.io.IOException;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Read on the existing Broker Binder identity, without spawning an Android VM per turn.
 * Binder calls cannot be interrupted. Bound both the wait and outstanding work; never
 * reuse a previous answer when a provider is unavailable or a grant changes. */
final class MemoryProviderClient {
    private static final String AUTHORITY = "org.agentos.memory";
    private static final ThreadPoolExecutor READS = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> {
                Thread thread = new Thread(work, "memory-context");
                thread.setDaemon(true);
                return thread;
            });

    static JSONObject context(JSONObject query) throws Exception {
        String input = query.toString();
        Future<JSONObject> read = READS.submit(() -> call("context", input));
        // Preserve the provider's original 12 s ceiling for a process cold start.
        // Normal requests return immediately on Binder completion.
        try { return read.get(12, TimeUnit.SECONDS); }
        catch (TimeoutException expired) { read.cancel(false); throw expired; }
    }

    static JSONObject call(String method, String input) throws Exception {
        Class<?> api = Class.forName("android.app.IActivityManager");
        Object manager = ActivityManager.class.getMethod("getService").invoke(null);
        IBinder token = new Binder();
        Object holder = api.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(manager, AUTHORITY, 0, token, "taku-memory");
        if (holder == null) throw new IOException("MEMORY_UNAVAILABLE");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            AttributionSource caller = new AttributionSource.Builder(android.os.Process.myUid()).setPackageName("root").build();
            Bundle reply = (Bundle) Class.forName("android.content.IContentProvider").getMethod("call",
                    AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, caller, AUTHORITY, method, input, null);
            if (reply == null) throw new IOException("MEMORY_UNAVAILABLE");
            JSONObject response = new JSONObject(reply.getString("result", "{}"));
            if (!response.optBoolean("ok")) throw new IOException(response.optString("message","MEMORY_UNAVAILABLE"));
            return response.getJSONObject("result");
        } finally {
            api.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                    .invoke(manager, AUTHORITY, token, 0);
        }
    }
}
