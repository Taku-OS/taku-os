package org.agentos.webpreview;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import android.webkit.WebView;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Trusted, bounded source transport. The renderer only ever sees a single immutable map. */
public final class PreviewProvider extends ContentProvider {
    private final Map<String, ProjectUpload> uploads = new HashMap<>();
    private ProjectStore store;
    private Path staging;
    private final Map<String, ProjectStore.Snapshot> checkouts = new LinkedHashMap<>();

    static ProjectStore store(Context context) {
        return new ProjectStore(new File(context.getNoBackupFilesDir(), "projects"));
    }

    @Override public boolean onCreate() {
        // Match the user origin and DOM storage policy without touching live application data.
        WebView.setDataDirectorySuffix("tests");
        store = store(getContext());
        staging = new File(getContext().getNoBackupFilesDir(), "staging").toPath();
        try {
            Files.createDirectories(staging);
            // The provider runs in one process. Reclaim only orphaned temporary upload files.
            try (var abandoned = Files.newDirectoryStream(staging, "asset-*.part")) {
                for (Path path : abandoned) Files.deleteIfExists(path);
            }
        } catch (IOException failure) {
            staging = null;
        }
        return true;
    }

    @Override public Bundle call(String method, String project, Bundle extras) {
        int uid = Binder.getCallingUid();
        boolean ownReceipt = uid == android.os.Process.myUid() && "receipt".equals(method);
        if (!ownReceipt && uid != 0 && uid != 1000 && uid != 2000 && getContext().getPackageManager()
                .checkSignatures(1000, uid) != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException("TRUSTED_WEB_CALLER_REQUIRED");
        }
        long token = Binder.clearCallingIdentity();
        try {
            Bundle out = new Bundle();
            JSONObject json = execute(method, project, extras == null ? Bundle.EMPTY : extras, uid, out);
            out.putBoolean("ok", true);
            out.putString("json", json.toString());
            return out;
        } catch (Exception failure) {
            Bundle result = new Bundle();
            result.putBoolean("ok", false);
            String message = failure.getMessage();
            result.putString("error", message != null && message.matches("[A-Z0-9_]{1,64}")
                    ? message : "WEB_OPERATION_FAILED");
            return result;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private JSONObject execute(String method, String project, Bundle args, int uid, Bundle out) throws Exception {
        JSONObject json = new JSONObject();
        if ("check".equals(method)) {
            var web = WebView.getCurrentWebViewPackage();
            if (web == null) throw new IOException("NO_WEBVIEW");
            return json.put("protocol", 1).put("webview", web.versionName).put("three", "0.180.0").put("claw", 1);
        }
        if ("list".equals(method)) return json.put("projects", new JSONArray(store.projects()));
        if (!ProjectStore.validProject(project)) throw new IOException("INVALID_PROJECT");
        json.put("project", project);
        if ("history".equals(method)) return json.put("current", store.current(project))
                .put("history", new JSONArray(store.history(project)));
        if ("begin".equals(method) || "append".equals(method) || "commit".equals(method))
            return upload(method, project, args, uid, out, json);

        String revision = args.getString("revision");
        if (!ProjectStore.validRevision(revision)) throw new IOException("INVALID_REVISION");
        json.put("revision", revision);
        if ("restore".equals(method)) {
            store.restore(project, args.getString("expected"), revision);
            return json;
        }
        String key = project + "@" + revision;
        // Validate at checkout, not once per 96 KiB read. Only this process writes immutable blobs.
        ProjectStore.Snapshot files;
        synchronized (checkouts) {
            files = "read".equals(method) ? checkouts.get(key) : null;
        }
        if (files == null) files = store.open(project, revision);
        var receipts = getContext().getSharedPreferences("receipts", Context.MODE_PRIVATE);
        switch (method) {
            case "files" -> {
                synchronized (checkouts) {
                    checkouts.put(key, files);
                    if (checkouts.size() > 4) checkouts.remove(checkouts.keySet().iterator().next());
                }
                out.putStringArray("paths", files.paths());
            }
            case "read" -> {
                var chunk = files.read(args.getString("path"), args.getInt("offset", -1));
                out.putByteArray("bytes", chunk.bytes());
                out.putBoolean("eof", chunk.eof());
            }
            case "evidence" -> { return PreviewEvidence.read(getContext(), key, out); }
            case "preview" -> {
                synchronized (PreviewSession.class) {
                    if (!receipts.edit().remove("checked:" + key).commit())
                        throw new IOException("RECEIPT_WRITE_FAILED");
                    String plan = args.getString("plan");
                    if (plan == null || plan.length() > 4096) throw new IOException("INVALID_PLAN");
                    long start = SystemClock.elapsedRealtime();
                    PreviewSession.run(getContext(), project, files, plan, json, out);
                    json.put("elapsedMs", SystemClock.elapsedRealtime() - start).put("actions", new JSONArray(plan));
                    json.put("cached", PreviewEvidence.save(getContext(), key, json, out.getByteArray("jpeg")));
                    if (out.getBoolean("passed") && json.getInt("gestures") > 0 && json.getBoolean("frameChanged")
                            && !receipts.edit().putBoolean("checked:" + key, true).commit())
                        throw new IOException("RECEIPT_WRITE_FAILED");
                }
            }
            case "deliver" -> {
                if (!revision.equals(store.current(project))) throw new IOException("REVISION_CONFLICT");
                if (!receipts.getBoolean("checked:" + key, false)) throw new IOException("TOUCH_PREVIEW_REQUIRED");
                if (!receipts.edit().putBoolean(key, true).commit()) throw new IOException("RECEIPT_WRITE_FAILED");
            }
            case "receipt" -> {
                if (!receipts.getBoolean(key, false)) throw new IOException("NOT_DELIVERED");
                if (!files.blobs().isEmpty()) {
                    Bundle access = getContext().getContentResolver().call(
                            Uri.parse("content://org.agentos.assistant.claw"), "webAccess", key, null);
                    if (access == null || !"BOUND".equals(access.getString("preview")))
                        throw new IOException("ACCOUNT_CHANGED");
                }
                json.put("claw", !files.blobs().isEmpty());
            }
            default -> throw new IOException("UNKNOWN_METHOD");
        }
        return json;
    }

    private synchronized JSONObject upload(String method, String project, Bundle args, int uid, Bundle out,
                                           JSONObject json) throws Exception {
        long now = SystemClock.elapsedRealtime();
        for (var it = uploads.values().iterator(); it.hasNext();) {
            ProjectUpload expired = it.next();
            if (expired.deadline < now) {
                it.remove();
                expired.discard();
            }
        }
        if ("begin".equals(method)) {
            String base = args.getString("expected");
            if (!store.current(project).equals(base)) throw new IOException("REVISION_CONFLICT");
            if (uploads.size() >= 4) throw new IOException("UPLOAD_BUSY");
            String id = UUID.randomUUID().toString();
            uploads.put(id, new ProjectUpload(uid, project, base, now + 120_000));
            out.putString("upload", id);
            return json;
        }
        String id = args.getString("upload");
        ProjectUpload upload = uploads.get(id);
        if (upload == null || upload.uid != uid || !project.equals(upload.project))
            throw new IOException("INVALID_UPLOAD");
        if ("commit".equals(method)) {
            uploads.remove(id);
            Map<String, byte[]> files = new HashMap<>();
            upload.files.forEach((path, bytes) -> files.put(path, bytes.toByteArray()));
            try {
                return json.put("revision", store.save(project, upload.expected, files, upload.blobs));
            } finally {
                upload.discard();
            }
        }
        try {
            upload.append(staging, args.getString("path"), args.getInt("offset", -1), args.getByteArray("bytes"));
        } catch (IOException invalid) {
            uploads.remove(id);
            upload.discard();
            throw invalid;
        }
        return json;
    }

    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
