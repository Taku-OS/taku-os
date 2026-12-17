package ai.taku.lab.claw;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Best-effort mirroring. Only fixed stage IDs and validated file counts cross the process boundary. */
final class PublishIsland {
    private static final Uri ENDPOINT = Uri.parse("content://org.agentos.assistant.claw.owner");
    private static final ScheduledExecutorService QUEUE = Executors.newSingleThreadScheduledExecutor();
    private final Context context;
    private final String owner, sha;
    private String latest;
    private boolean queued;

    PublishIsland(Context context, String owner, String sha) {
        this.context = context.getApplicationContext();
        this.owner = owner;
        this.sha = sha;
    }

    void transfer(JSONObject event) {
        String message = Works.islandTransfer(event);
        if (message != null) post(message);
    }

    synchronized void post(String event) {
        // Collapse bursts. Never perform notification IPC on the UI or CLI output reader thread.
        latest = event;
        if (queued) return;
        queued = true;
        QUEUE.schedule(this::flush, 250, TimeUnit.MILLISECONDS);
    }

    private void flush() {
        String event;
        synchronized (this) {
            queued = false;
            event = latest;
        }
        try {
            Bundle data = new Bundle();
            data.putString("owner",owner);
            data.putString("sha",sha);
            Bundle reply = context.getContentResolver().call(ENDPOINT,"siteProgress",event,data);
            if (reply == null || !"OK".equals(reply.getString("preview"))) Publisher.safeLog("island","unavailable");
        } catch (RuntimeException ignored) {
            // Older system images still use the in-app progress indicator.
            Publisher.safeLog("island","unsupported");
        }
    }
}
