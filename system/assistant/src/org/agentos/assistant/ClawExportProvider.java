package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.Signature;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

/** One-way export of a locally assembled, template-checked game. No arbitrary path or provider. */
public final class ClawExportProvider extends ContentProvider {
    private static final String AUTH = "org.agentos.assistant.claw";
    private static final String[] COLUMNS = {"state","name","media_id","sha256","bytes"};
    private static final String ID = "[0-9a-f]{16}";
    private static final String FOLDER = "claw[.][a-zA-Z0-9]{8}";
    private static final String DIGEST = "[0-9a-f]{64}";
    private static final Path ROOT = Paths.get("/data/local/agentos/work");
    private static final Uri DOWNLOADS = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<String,Job> jobs = new LinkedHashMap<>();
    private boolean busy;

    private static final class Job {
        final int uid;
        final String name, folder, sha;
        final long start = SystemClock.elapsedRealtime();
        volatile Object[] result = {"pending","-",0,"-",0};
        Job(int uid, String id, String folder, String sha) {
            this.uid = uid;
            this.name = "Taku-Claw-" + id + ".html";
            this.folder = folder;
            this.sha = sha;
        }
        void check() throws IOException {
            if (SystemClock.elapsedRealtime() - start > 75000L) throw new IOException("TIMEOUT");
        }
        void fail(String error) { result = new Object[]{"failed",error,0,"-",0}; }
    }

    @Override public boolean onCreate() { return true; }

    private int caller() {
        int uid = Binder.getCallingUid();
        if (uid != 0 && uid != android.os.Process.SYSTEM_UID && uid != android.os.Process.SHELL_UID
                && (!UserHandle.getUserHandleForUid(uid).equals(android.os.Process.myUserHandle())
                || getContext().getPackageManager().checkSignatures(android.os.Process.SYSTEM_UID,uid)
                    != PackageManager.SIGNATURE_MATCH))
            throw new SecurityException("CLAW_TRUSTED_CALLER_REQUIRED");
        return uid;
    }

    @Override public Bundle call(String method, String id, Bundle extras) {
        if ("siteProgress".equals(method)) return siteProgress(id, extras);
        if ("shareWeb".equals(method)) return shareWeb(id, extras);
        if ("webAccess".equals(method)) return webAccess(id, null);
        int uid = caller();
        if ("bindWeb".equals(method)) {
            if (extras == null || !extras.keySet().equals(Set.of("owner")) || extras.getString("owner") == null)
                throw new IllegalArgumentException("INVALID_WEB_BINDING");
            return webAccess(id, extras.getString("owner"));
        }
        if ("modelProgress".equals(method)) {
            if (id == null || !id.matches("[a-f0-9]{8}:(clear|[0-8]:[0-8]:[0-8]:[1-8])"))
                throw new IllegalArgumentException("INVALID_MODEL_PROGRESS");
            String event = id.substring(9);
            long identity = Binder.clearCallingIdentity();
            try {
                ClawIsland.show(getContext(), "claw-model-" + id.substring(0,8),
                        "clear".equals(event) ? null : ClawIsland.generation(event), null, null);
                return previewResult("OK");
            } catch (IllegalArgumentException e) { throw e; }
            catch (Exception e) { return previewResult("UNAVAILABLE"); }
            finally { Binder.restoreCallingIdentity(identity); }
        }
        if ("preview".equals(method)) return preview(id, extras, false);
        if ("previewWeb".equals(method)) return preview(id, extras, true);
        if (!"export".equals(method) || id == null || !id.matches(ID)
                || extras == null || !extras.keySet().equals(Set.of("folder","sha256")))
            throw new IllegalArgumentException("INVALID_REQUEST");
        String folder = extras.getString("folder"), sha = extras.getString("sha256");
        if (folder == null || !folder.matches(FOLDER) || sha == null || !sha.matches(DIGEST))
            throw new IllegalArgumentException("INVALID_REQUEST");
        Job job = new Job(uid,id,folder,sha);
        synchronized (jobs) {
            if (busy) throw new IllegalStateException("EXPORT_BUSY");
            jobs.values().removeIf(j -> job.start - j.start > 600000L);
            if (jobs.containsKey(id)) throw new IllegalStateException("DUPLICATE_REQUEST");
            if (jobs.size() >= 32) throw new IllegalStateException("EXPORT_RATE_LIMIT");
            jobs.put(id,job);
            busy = true;
            try { worker.execute(() -> run(job)); }
            catch (RuntimeException e) { jobs.remove(id); busy = false; throw e; }
        }
        Bundle b = new Bundle();
        b.putBoolean("accepted",true);
        return b;
    }

    // This is a single fixed, local transfer. No caller-supplied component, URI, flags or display.
    private static final String PREVIEW_CERT =
            "0acfdaf5238870fc106b0a16e082941a5a8cd6f9972c7f396412c240ed3d0e1b";

    // Only the pinned preview app may mirror its own counters. Unlike preview/export this
    // endpoint cannot launch anything. The sole PendingIntent returns to its protected alias.
    private Bundle siteProgress(String event, Bundle data) {
        int uid = Binder.getCallingUid();
        if (data == null || !data.keySet().equals(Set.of("owner", "sha")))
            throw new IllegalArgumentException("INVALID_SITE_PROGRESS");
        String owner = data.getString("owner"), sha = data.getString("sha");
        if (owner == null || !owner.matches(DIGEST) || sha == null || !sha.matches(DIGEST))
            throw new IllegalArgumentException("INVALID_SITE_WORK");
        long identity = Binder.clearCallingIdentity();
        try {
            PackageManager pm = getContext().getPackageManager();
            String app = ClawHandoff.APP;
            PackageInfo info = pm.getPackageInfo(app, PackageManager.GET_SIGNING_CERTIFICATES);
            Signature[] signers = info.signingInfo.getApkContentsSigners();
            if (uid != info.applicationInfo.uid || signers == null || signers.length != 1 ||
                    !PREVIEW_CERT.equals(HexFormat.of().formatHex(ClawDocument.sha256().digest(signers[0].toByteArray()))))
                throw new SecurityException("UNTRUSTED_CLAW_APP");
            String tag = "claw-share-" + HexFormat.of().formatHex(ClawDocument.sha256().digest(
                    (owner + sha).getBytes(java.nio.charset.StandardCharsets.US_ASCII))).substring(0,24);
            if ("clear".equals(event)) {
                ClawIsland.show(getContext(), tag, null, null, null);
                return previewResult("OK");
            }
            if (!AppPermissionProvider.isAllowedLocal(getContext(),uid,AppPermissionCatalog.SCOPE_TAKU_CONTROL))
                return previewResult("PERMISSION_REQUIRED");
            String sub = TakuAuthManager.get(getContext()).getLocalAccountSubject();
            if (!owner.equals(HexFormat.of().formatHex(ClawDocument.sha256().digest(
                    sub.getBytes(java.nio.charset.StandardCharsets.UTF_8)))))
                return previewResult("ACCOUNT_CHANGED");
            ClawIsland.Frame frame = ClawIsland.publication(event);
            if (frame.share()) {
                ActivityInfo target = pm.getActivityInfo(new ComponentName(app, app + ".IslandShare"),0);
                if (!target.exported || !target.enabled || !"android.permission.DUMP".equals(target.permission)
                        || target.applicationInfo.uid != uid) return previewResult("UNTRUSTED");
            }
            ClawIsland.show(getContext(),tag,frame,owner,sha);
            return previewResult("OK");
        } catch (SecurityException | IllegalArgumentException e) { throw e; }
        catch (Exception e) { return previewResult("UNAVAILABLE"); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    // The read-only system preview can ask only whether this delivered version may open.
    // No identity, path, token or Agent method is exposed to the browser or the preview app.
    private synchronized Bundle webAccess(String key, String requestedOwner) {
        if (key == null || !key.matches("[a-z][a-z0-9-]{0,47}@[a-f0-9]{64}"))
            throw new IllegalArgumentException("INVALID_WEB_BINDING");
        int uid = Binder.getCallingUid();
        long identity = Binder.clearCallingIdentity();
        try {
            if (requestedOwner == null) requirePreview(uid);
            String sub = TakuAuthManager.get(getContext()).getLocalAccountSubject();
            String owner = HexFormat.of().formatHex(ClawDocument.sha256().digest(sub.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            var records = getContext().getSharedPreferences("claw-web-owners", 0);
            String bound = records.getString(key,null);
            if (requestedOwner == null) return previewResult(owner.equals(bound) ? "BOUND" : "DENIED");
            if (!owner.equals(requestedOwner) || bound != null && !owner.equals(bound))
                return previewResult("ACCOUNT_CHANGED");
            if (bound == null && !records.edit().putString(key,owner).commit()) return previewResult("BIND_FAILED");
            return previewResult("BOUND");
        } catch (SecurityException denied) { throw denied; }
        catch (Exception unavailable) { return previewResult("DENIED"); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    private final ClawPreviewShare shares = new ClawPreviewShare();

    private void requirePreview(int uid) throws PackageManager.NameNotFoundException {
        var app = getContext().getPackageManager().getApplicationInfo("org.agentos.webpreview",
                PackageManager.MATCH_SYSTEM_ONLY);
        if (uid != app.uid || !UserHandle.getUserHandleForUid(uid).equals(android.os.Process.myUserHandle()))
            throw new SecurityException("TRUSTED_WEB_HOST_REQUIRED");
    }

    private String previewOwner() throws IOException {
        try {
            String sub = TakuAuthManager.get(getContext()).getLocalAccountSubject();
            return ClawJobs.hash(sub.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception signedOut) { throw new IOException("ACCOUNT_CHANGED"); }
    }

    // Do not hold the webAccess monitor across Binder. Receipt verification calls back into it.
    private Bundle shareWeb(String key, Bundle extras) {
        int uid = Binder.getCallingUid();
        long token = Binder.clearCallingIdentity();
        try {
            requirePreview(uid);
            if (extras != null && !extras.isEmpty()) return previewResult("UNAVAILABLE");
            var pm = getContext().getPackageManager();
            var provider = pm.resolveContentProvider("org.agentos.webpreview", PackageManager.MATCH_SYSTEM_ONLY);
            if (provider == null || provider.applicationInfo.uid != uid
                    || !"org.agentos.webpreview".equals(provider.packageName)) return previewResult("UNTRUSTED");
            try (var client = getContext().getContentResolver().acquireContentProviderClient(provider.authority)) {
                if (client == null) return previewResult("UNAVAILABLE");
                shares.share(key, getContext().getCacheDir().toPath(), new ClawPreviewShare.Store() {
                    @Override public String owner() throws Exception {
                        String owner = previewOwner();
                        return owner.equals(getContext().getSharedPreferences("claw-web-owners", 0)
                                .getString(key,null)) ? owner : null;
                    }
                    private Bundle request(String method, String project, String rev, String path, int offset)
                            throws Exception {
                        Bundle args = new Bundle();
                        args.putString("revision", rev);
                        if (path != null) {
                            args.putString("path", path);
                            args.putInt("offset", offset);
                        }
                        Bundle result = client.call(method, project, args);
                        if (result == null) throw new IOException("UNAVAILABLE");
                        if (!result.getBoolean("ok")) {
                            if ("ACCOUNT_CHANGED".equals(result.getString("error"))) throw new IOException("ACCOUNT_CHANGED");
                            throw new IOException("UNAVAILABLE");
                        }
                        return result;
                    }
                    @Override public boolean delivered(String project, String rev) throws Exception {
                        Bundle result = request("receipt",project,rev,null,0);
                        var json = new org.json.JSONObject(result.getString("json"));
                        return project.equals(json.getString("project")) && rev.equals(json.getString("revision"))
                                && json.getBoolean("claw");
                    }
                    @Override public String[] paths(String project, String rev) throws Exception {
                        return request("files",project,rev,null,0).getStringArray("paths");
                    }
                    @Override public ClawPreviewShare.Chunk read(String project, String rev, String path, int offset)
                            throws Exception {
                        Bundle chunk = request("read",project,rev,path,offset);
                        return new ClawPreviewShare.Chunk(chunk.getByteArray("bytes"),chunk.getBoolean("eof"));
                    }
                }, (owner, digest, file) -> {
                    try (InputStream in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                        ClawHandoff.serve(in,Math.toIntExact(Files.size(file)),true,(port,channel) -> {
                            Bundle args = new Bundle();
                            args.putInt("port",port);
                            args.putString("owner",owner);
                            args.putString("channel",channel);
                            String state = preview(digest,args,true,true).getString("preview");
                            if (!"OPENED".equals(state)) throw new IOException(state);
                        });
                    }
                });
                return previewResult("OK");
            }
        } catch (SecurityException denied) { throw denied; }
        catch (Exception failure) {
            String reason = failure.getMessage();
            return previewResult(reason != null && Set.of("ACCOUNT_CHANGED", "BUSY", "PERMISSION_REQUIRED",
                    "UNTRUSTED").contains(reason) ? reason : "UNAVAILABLE");
        } finally { Binder.restoreCallingIdentity(token); }
    }

    private Bundle preview(String sha, Bundle extras, boolean web) {
        return preview(sha, extras, web, false);
    }

    private Bundle preview(String sha, Bundle extras, boolean web, boolean review) {
        if (sha == null || !sha.matches(DIGEST) || extras == null
                || !extras.keySet().equals(Set.of("port", "owner", "channel")))
            throw new IllegalArgumentException("INVALID_PREVIEW");
        int port = extras.getInt("port", -1);
        String owner = extras.getString("owner"), channel = extras.getString("channel");
        if (port < 1024 || port > 65535 || owner == null || !owner.matches(DIGEST)
                || channel == null || !channel.matches(DIGEST))
            throw new IllegalArgumentException("INVALID_PREVIEW");
        long token = Binder.clearCallingIdentity();
        try {
            String app = ClawHandoff.APP;
            PackageManager pm = getContext().getPackageManager();
            PackageInfo info = pm.getPackageInfo(app, PackageManager.GET_SIGNING_CERTIFICATES);
            Signature[] signers = info.signingInfo.getApkContentsSigners();
            ComponentName component = new ComponentName(app, app + ".ImportActivity");
            ActivityInfo target = pm.getActivityInfo(component, 0);
            if (signers == null || signers.length != 1 || !PREVIEW_CERT.equals(HexFormat.of().formatHex(
                    ClawDocument.sha256().digest(signers[0].toByteArray())))
                    || !target.exported || !target.enabled || !"android.permission.DUMP".equals(target.permission)
                    || target.applicationInfo.uid != info.applicationInfo.uid || info.getLongVersionCode() < (web ? 5 : 2))
                return previewResult("UNTRUSTED");
            if (!AppPermissionProvider.isAllowedLocal(getContext(), target.applicationInfo.uid,
                    AppPermissionCatalog.SCOPE_TAKU_CONTROL))
                return previewResult("PERMISSION_REQUIRED");
            try {
                if (!owner.equals(previewOwner())) return previewResult("ACCOUNT_CHANGED");
            } catch (IOException signedOut) { return previewResult("ACCOUNT_CHANGED"); }
            if (review && (!web || info.getLongVersionCode() < 6)) return previewResult("UNTRUSTED");
            Intent preview = new Intent(app + (web ? ".IMPORT_WEB" : ".IMPORT")).setComponent(component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                    .putExtra("port", port).putExtra("owner", owner)
                    .putExtra("channel", channel).putExtra("sha256", sha);
            if (review) preview.putExtra("review",true);
            getContext().startActivity(preview);
            return previewResult("OPENED");
        } catch (Exception unavailable) {
            return previewResult("UNAVAILABLE");
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static Bundle previewResult(String state) {
        Bundle result = new Bundle();
        result.putString("preview", state);
        return result;
    }

    @Override public Cursor query(Uri uri, String[] projection, String where, String[] args, String sort) {
        String path = uri.getEncodedPath();
        if ("/owner".equals(path) && ("content://" + AUTH + ".owner/owner").equals(uri.toString())
                && projection == null && where == null && args == null && sort == null) {
            int caller = Binder.getCallingUid();
            if (!AppPermissionProvider.isAllowedLocal(getContext(), caller, AppPermissionCatalog.SCOPE_TAKU_CONTROL))
                throw new SecurityException("CLAW_OWNER_PERMISSION_REQUIRED");
            MatrixCursor result = new MatrixCursor(new String[]{"owner"});
            try {
                String sub = TakuAuthManager.get(getContext()).getLocalAccountSubject();
                result.addRow(new Object[]{HexFormat.of().formatHex(ClawDocument.sha256().digest(
                        sub.getBytes(java.nio.charset.StandardCharsets.UTF_8)))});
            } catch (Exception unavailable) { /* No current owner. Never fall back to a previous session. */ }
            return result;
        }
        int uid = caller();
        if (!"content".equals(uri.getScheme()) || !AUTH.equals(uri.getEncodedAuthority())
                || uri.getEncodedFragment() != null || uri.getEncodedQuery() != null
                || path == null || !path.matches("/status/" + ID)
                || projection != null || where != null || args != null || sort != null)
            throw new IllegalArgumentException("INVALID_STATUS");
        MatrixCursor cursor = new MatrixCursor(COLUMNS);
        synchronized (jobs) {
            Job job = jobs.get(path.substring(8));
            if (job != null && job.uid == uid && SystemClock.elapsedRealtime() - job.start <= 600000L)
                cursor.addRow(job.result);
        }
        return cursor;
    }

    private void run(Job job) {
        try (DirectoryStream<Path> root = Files.newDirectoryStream(ROOT)) {
            if (!(root instanceof SecureDirectoryStream<?>)) throw new IOException("WORKSPACE_UNAVAILABLE");
            try (SecureDirectoryStream<Path> folder = ((SecureDirectoryStream<Path>)root)
                       .newDirectoryStream(Paths.get(job.folder),NOFOLLOW_LINKS)) {
                Path game = Paths.get("game.html");
                var stat = folder.getFileAttributeView(game, BasicFileAttributeView.class, NOFOLLOW_LINKS)
                        .readAttributes();
                if (!stat.isRegularFile() || stat.size() <= 0 || stat.size() > ClawDocument.MAX)
                    throw new IOException("SIZE_LIMIT");
                try (InputStream source = Channels.newInputStream(folder.newByteChannel(game,Set.of(READ,NOFOLLOW_LINKS)));
                     InputStream template = getContext().getAssets().open(ClawDocument.TEMPLATE)) {
                    publish(job,source,template);
                }
            }
        } catch (Exception error) {
            if (!"ready".equals(job.result[0])) {
                String code = String.valueOf(error.getMessage());
                job.fail(Set.of("SIZE_LIMIT","TIMEOUT","INVALID_HTML").contains(code) ? code : "SAVE_FAILED");
            }
        } finally {
            synchronized (jobs) { busy = false; }
        }
    }

    private void publish(Job job, InputStream source, InputStream template) throws IOException {
        ContentResolver resolver = getContext().getContentResolver();
        ContentValues meta = new ContentValues();
        meta.put(MediaColumns.DISPLAY_NAME,job.name);
        meta.put(MediaColumns.MIME_TYPE,"text/html");
        meta.put(MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS + "/");
        meta.put(MediaColumns.IS_PENDING,1);
        job.check();
        Uri file = resolver.insert(DOWNLOADS,meta);
        if (file == null) throw new IOException("SAVE_FAILED");
        boolean published = false;
        try {
            long id = ContentUris.parseId(file);
            if (id <= 0) throw new IOException("SAVE_FAILED");
            long bytes;
            try (OutputStream out = resolver.openOutputStream(file,"w")) {
                if (out == null) throw new IOException("SAVE_FAILED");
                bytes = ClawDocument.copy(source,template,out,job.sha,job::check);
            }
            String[] fields = {MediaColumns.DISPLAY_NAME,MediaColumns.MIME_TYPE,MediaColumns.IS_PENDING};
            try (Cursor info = resolver.query(file,fields,null,null,null)) {
                if (info == null || !info.moveToFirst() || !job.name.equals(info.getString(0))
                        || !"text/html".equals(info.getString(1)) || info.getInt(2) != 1)
                    throw new IOException("SAVE_FAILED");
            }
            try (InputStream stored = resolver.openInputStream(file)) {
                if (stored == null) throw new IOException("SAVE_FAILED");
                MessageDigest sha = ClawDocument.sha256();
                byte[] buffer = new byte[65536];
                long read = 0;
                int n;
                while ((n = stored.read(buffer)) > 0) {
                    job.check();
                    read += n;
                    if (read > bytes) throw new IOException("SAVE_FAILED");
                    sha.update(buffer,0,n);
                }
                if (read != bytes || !job.sha.equals(HexFormat.of().formatHex(sha.digest())))
                    throw new IOException("SAVE_FAILED");
            }
            job.check();
            ContentValues done = new ContentValues();
            done.put(MediaColumns.IS_PENDING,0);
            if (resolver.update(file,done,null,null) != 1) throw new IOException("SAVE_FAILED");
            published = true;
            job.result = new Object[]{"ready",job.name,id,job.sha,bytes};
        } finally {
            if (!published) resolver.delete(file,null,null);
        }
    }

    @Override public String getType(Uri uri) { caller(); return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
