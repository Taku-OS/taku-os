package org.agentos.generated.figurine;

import android.content.Context;
import android.util.Base64;
import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The STL exports of one viewer Activity, one at a time, whether the export button or the Agent
 * asked. Each export belongs to the page that streams it and is cut from a snapshot of the settings
 * taken when it starts. One worker thread runs everything that touches an export: registering it,
 * creating and writing its file, finishing it and cancelling it. A page that goes away has its
 * unfinished exports closed, which removes their pending rows; whatever reaches the worker for it
 * afterwards is ignored. Every export is settled exactly once, on the worker: its result is final.
 */
final class StlExports {
    /** One loaded viewer page. Its state is read and written only on the worker. */
    static final class Page {
        private boolean closed;
    }

    /**
     * Where settled exports go, called on the worker: the page that started the export, the Agent
     * request it serves or null, and the result with the settings and file name it was cut from.
     */
    interface Report {
        void settled(Page page, String request, JSONObject result);
    }

    /** Why an export could not start: another is running, or its page is closed. */
    static final class Refused extends Exception {
        final String code;

        Refused(String code) {
            super(code);
            this.code = code;
        }
    }

    private static final class Export {
        final Page page;
        final String request, name;
        final JSONObject settings;
        StlSaver saver;

        Export(Page page, String request, JSONObject settings) {
            this.page = page;
            this.request = request;
            this.settings = settings;
            this.name = fileName(settings);
        }
    }

    private final Context context;
    private final Report report;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Export> open = new HashMap<>();

    StlExports(Context context, Report report) {
        this.context = context;
        this.report = report;
    }

    Page page() {
        return new Page();
    }

    /**
     * Registers an export of [page] cut from [settings], a snapshot of height and dish, for Agent
     * [request] or the export button (null); the request to send the page.
     */
    JSONObject start(Page page, JSONObject settings, String request) throws Refused {
        String token = UUID.randomUUID().toString();
        String refusal = call(() -> {
            if (page.closed) return "closed";
            if (!open.isEmpty()) return "busy";
            open.put(token, new Export(page, request, settings));
            return null;
        }, "closed");
        if (refusal != null) throw new Refused(refusal);
        return json("token", token, "triangleLimit", StlSaver.MAX_TRIANGLES,
                "height", settings.optInt("height"), "dish", settings.optBoolean("dish"));
    }

    static String fileName(JSONObject settings) {
        return "TakuFigurine-" + settings.optInt("height") + "mm" + (settings.optBoolean("dish") ? "-dish" : "") + ".stl";
    }

    /** Appends one chunk; false tells the page to stop streaming. */
    boolean chunk(Page page, String token, String base64) {
        return call(() -> {
            Export export = find(page, token);
            if (export == null) return false;
            try {
                if (export.saver == null) export.saver = new StlSaver(context, export.name);
                byte[] bytes = Base64.decode(base64, Base64.NO_WRAP);
                export.saver.write(bytes, bytes.length);
                return true;
            } catch (IOException | RuntimeException e) {
                settle(token, failure(e));
                return false;
            }
        }, false);
    }

    void end(Page page, String token, long length) {
        run(() -> {
            Export export = find(page, token);
            if (export == null) return;
            if (export.saver == null) {
                settle(token, failure(new StlSaver.Failure("incomplete")));
                return;
            }
            try {
                export.saver.finish(length);
                settle(token, result(true, "uri", export.saver.uri().toString()));
            } catch (IOException | RuntimeException e) {
                // MediaStore may throw unchecked; the export still settles and its pending row goes.
                settle(token, failure(e));
            }
        });
    }

    /** The page could not cut the model: too many triangles ("too_large") or any other [error]. */
    void failed(Page page, String token, String error, String message) {
        run(() -> {
            if (find(page, token) == null) return;
            settle(token, "too_large".equals(error)
                    ? failure(new StlSaver.Failure("too_large"))
                    : result(false, "error", "build", "message", message));
        });
    }

    /** Closes [page]: its unfinished exports are cancelled and their pending rows removed. */
    void close(Page page) {
        run(() -> {
            page.closed = true;
            for (Iterator<Map.Entry<String, Export>> i = open.entrySet().iterator(); i.hasNext(); ) {
                Map.Entry<String, Export> entry = i.next();
                if (entry.getValue().page != page) continue;
                i.remove();
                cancel(entry.getValue());
            }
        });
    }

    /** Closes every page, lets the queued work drain and stops the worker. */
    void shutdown() {
        run(() -> {
            for (Export export : open.values()) {
                export.page.closed = true;
                cancel(export);
            }
            open.clear();
        });
        worker.shutdown();
    }

    private Export find(Page page, String token) {
        Export export = token == null ? null : open.get(token);
        return export != null && export.page == page ? export : null;
    }

    private void settle(String token, JSONObject result) {
        Export export = open.remove(token);
        if (export.saver != null) export.saver.close();
        report(export, result);
    }

    private void cancel(Export export) {
        if (export.saver != null) export.saver.close();
        report(export, result(false, "error", "closed"));
    }

    private void report(Export export, JSONObject result) {
        try {
            result.put("name", export.name).put("settings", export.settings);
        } catch (JSONException e) { throw new IllegalStateException(e); }
        report.settled(export.page, export.request, result);
    }

    // The page words results in its language; the host only reports what happened.
    private static JSONObject result(boolean ok, Object... fields) {
        Object[] all = new Object[fields.length + 2];
        all[0] = "ok";
        all[1] = ok;
        System.arraycopy(fields, 0, all, 2, fields.length);
        return json(all);
    }

    private static JSONObject json(Object... fields) {
        try {
            JSONObject object = new JSONObject();
            for (int i = 0; i < fields.length; i += 2) object.put((String) fields[i], fields[i + 1]);
            return object;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static JSONObject failure(Exception error) {
        return result(false, "error", error instanceof StlSaver.Failure failure ? failure.code : "save",
                "limit", StlSaver.MAX_TRIANGLES);
    }

    private void run(Runnable task) {
        try {
            worker.execute(task);
        } catch (RejectedExecutionException closed) {
            // The Activity is gone and its exports were already cancelled.
        }
    }

    private <T> T call(Callable<T> task, T whenClosed) {
        try {
            return worker.submit(task).get();
        } catch (RejectedExecutionException closed) {
            return whenClosed;
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return whenClosed;
        }
    }
}
