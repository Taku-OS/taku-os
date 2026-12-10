package org.agentos.localinstaller;

import android.app.PendingIntent;
import android.content.*;
import android.content.pm.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.os.Process;

import org.agentos.surfaces.SurfaceSpec;
import org.agentos.surfaces.client.SurfaceClient;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

public final class InstallProvider extends ContentProvider {
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private final Executor executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Job> requests = new HashMap<>();
    private Job latest;

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final int owner;
        final CompletableFuture<Boolean> approval = new CompletableFuture<>();
        volatile String state = "uploading";
        volatile String error = "";
        volatile String packageName = "";
        final long created = SystemClock.elapsedRealtime();
        int received;
        Job(int owner) { this.owner = owner; }
    }

    @Override public boolean onCreate() {
        // The provider owns this directory. Process death invalidates every outstanding approval.
        File[] leftovers = staging().listFiles();
        if (leftovers != null) for (File file : leftovers) file.delete();
        PackageInstaller installer = getContext().getPackageManager().getPackageInstaller();
        for (var session : installer.getMySessions()) {
            if (!session.isCommitted()) installer.abandonSession(session.getSessionId());
        }
        return true;
    }

    private File staging() {
        return new File(getContext().getNoBackupFilesDir(), "staging");
    }

    private int trustedCaller() {
        Context context = Objects.requireNonNull(getContext());
        int uid = Binder.getCallingUid();
        if (uid == Process.SYSTEM_UID) return uid;
        PackageManager pm = context.getPackageManager();
        ApkPolicy.require(uid >= Process.FIRST_APPLICATION_UID && uid < 100000
                && pm.checkSignatures("android", context.getPackageName()) == PackageManager.SIGNATURE_MATCH
                && pm.checkSignatures(Process.SYSTEM_UID, uid) == PackageManager.SIGNATURE_MATCH
                && Arrays.equals(pm.getPackagesForUid(uid), new String[]{"org.agentos.agent"}), "Untrusted installer caller");
        return uid;
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle extras) {
        int uid = trustedCaller();
        if ("check".equals(method)) {
            Bundle result = new Bundle();
            result.putBoolean("ready", true);
            return result;
        }
        if ("begin".equals(method)) {
            if (latest != null && SystemClock.elapsedRealtime() - latest.created > 60000) expireUpload(latest);
            ApkPolicy.require(latest == null || Set.of("installed", "failed", "cancelled").contains(latest.state), "Installer is busy");
            Job job = new Job(uid);
            try {
                Files.createDirectories(staging().toPath(), PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
                createPrivateFile(unsigned(job));
            } catch (IOException failure) { throw new IllegalStateException("Cannot stage installation", failure); }
            requests.put(job.id, job);
            latest = job;
            main.postDelayed(() -> expireUpload(job), 60000);
            Bundle result = new Bundle();
            result.putString("id", job.id);
            return result;
        }
        Job job = requests.get(arg);
        ApkPolicy.require(job != null && job.owner == uid, "Unknown install request");
        if ("status".equals(method)) {
            Bundle result = new Bundle();
            result.putString("state", job.state);
            result.putString("error", job.error);
            result.putString("package", job.packageName);
            return result;
        }
        ApkPolicy.require(job.state.equals("uploading") && SystemClock.elapsedRealtime() - job.created <= 60000, "Upload has ended");
        if ("append".equals(method)) {
            byte[] bytes = extras == null ? null : extras.getByteArray("bytes");
            ApkPolicy.require(bytes != null && bytes.length > 0 && bytes.length <= 131072
                    && job.received + bytes.length <= MAX_BYTES && extras.getInt("offset", -1) == job.received, "Invalid APK chunk");
            try { Files.write(unsigned(job).toPath(), bytes, StandardOpenOption.APPEND); }
            catch (IOException failure) {
                unsigned(job).delete();
                job.state = "failed";
                retire(job);
                throw new IllegalStateException("Cannot write APK", failure);
            }
            job.received += bytes.length;
        } else {
            ApkPolicy.require("finish".equals(method) && extras != null && job.received > 0
                    && extras.getLong("size", -1) == job.received, "Incomplete APK");
            job.state = "checking";
            executor.execute(() -> run(job));
        }
        return Bundle.EMPTY;
    }

    private File unsigned(Job job) { return new File(staging(), job.id + ".unsigned.apk"); }

    private synchronized void expireUpload(Job job) {
        if (job.state.equals("uploading")) {
            unsigned(job).delete();
            job.state = "cancelled";
            retire(job);
        }
    }

    private void retire(Job job) {
        main.postDelayed(() -> {
            synchronized (this) { requests.remove(job.id); }
        }, 60000);
    }

    private static void createPrivateFile(File file) throws IOException {
        Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    private void run(Job job) {
        File raw = unsigned(job);
        File signed = new File(staging(), job.id + ".apk");
        try {
            Context context = Objects.requireNonNull(getContext());
            ApkPolicy.checkUnsigned(raw);
            PackageInfo build = ApkPolicy.inspect(context, raw);
            DeviceIdentity identity = DeviceIdentity.load();
            ApkPolicy.checkInstalled(context.getPackageManager(), build.packageName, identity.certificate());
            createPrivateFile(signed);
            ApkPolicy.sign(raw, signed, identity);
            ApkPolicy.verify(signed, identity.certificate(), Build.VERSION.SDK_INT);
            PackageInfo info = ApkPolicy.inspect(context, signed);
            ApkPolicy.require(info.packageName.equals(build.packageName) && info.getLongVersionCode() == build.getLongVersionCode(),
                    "Package changed during signing");
            job.packageName = info.packageName;
            String digest = digest(signed);
            job.state = "waiting_for_user";
            main.post(() -> showApproval(job, info, digest));
            if (!job.approval.get(3, TimeUnit.MINUTES)) {
                job.state = "cancelled";
                return;
            }
            job.state = "installing";
            ApkPolicy.checkInstalled(context.getPackageManager(), info.packageName, identity.certificate());
            install(context, signed, info, digest);
            PackageInfo installed = context.getPackageManager().getPackageInfo(info.packageName, 0);
            ApkPolicy.require(installed.getLongVersionCode() == info.getLongVersionCode()
                    && digest.equals(digest(new File(installed.applicationInfo.sourceDir))), "Installed APK differs from the approved build");
            job.state = "installed";
        } catch (Exception failure) {
            job.error = failure.getClass().getSimpleName() + ": " + Objects.toString(failure.getMessage(), "Installation failed");
            job.state = "failed";
        } finally {
            job.approval.complete(false);
            raw.delete();
            signed.delete();
            retire(job);
        }
    }

    private static String digest(File file) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file.toPath())) {
            byte[] bytes = new byte[65536];
            int read;
            while ((read = in.read(bytes)) != -1) hash.update(bytes, 0, read);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private void showApproval(Job job, PackageInfo info, String digest) {
        class Card implements SurfaceClient.Listener {
            final SurfaceClient client = new SurfaceClient(getContext(), this);
            @Override public void onConnected() {
                if (job.approval.isDone()) return;
                try {
                    var card = SurfaceSpec.choice(job.id, 1, "Install this local app?", info.packageName,
                            List.of(new SurfaceSpec.Action("install", "Install", true), new SurfaceSpec.Action("cancel", "Cancel", false)))
                            .withBlocks(List.of(new SurfaceSpec.Block("field", "Version", Long.toString(info.getLongVersionCode())),
                                    new SurfaceSpec.Block("field", "APK SHA-256", digest),
                                    new SurfaceSpec.Block("field", "Permissions", info.requestedPermissions == null ? "None" : String.join(", ", info.requestedPermissions))))
                            .withInitialState("expanded").withTtlMs(180000);
                    client.publish(card);
                } catch (Exception unavailable) { job.approval.completeExceptionally(unavailable); }
            }
            @Override public void onEvent(String type, String id, long revision, String value) {
                if (!job.id.equals(id)) return;
                if ("action".equals(type) && revision == 1) job.approval.complete("install".equals(value));
                else if (Set.of("dismissed", "expired", "error").contains(type)) job.approval.complete(false);
            }
        }
        PackageManager pm = getContext().getPackageManager();
        try {
            ApplicationInfo host = pm.getApplicationInfo("org.agentos.surfaces", PackageManager.MATCH_SYSTEM_ONLY);
            ApkPolicy.require((host.flags & ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    pm.checkSignatures("android", host.packageName) == PackageManager.SIGNATURE_MATCH, "Untrusted approval host");
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            job.approval.completeExceptionally(unavailable);
            return;
        }
        Card card = new Card();
        job.approval.whenComplete((accepted, error) -> main.post(card.client::close));
        try { card.client.connect(); }
        catch (RuntimeException unavailable) { job.approval.completeExceptionally(unavailable); }
    }

    private static void install(Context context, File signed, PackageInfo info, String approvedDigest) throws Exception {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        var params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(info.packageName);
        params.setSize(signed.length());
        int id = installer.createSession(params);
        boolean committed = false;
        String action = context.getPackageName() + ".RESULT." + UUID.randomUUID();
        CompletableFuture<Integer> result = new CompletableFuture<>();
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != id) return;
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
                    try {
                        PackageManager pm = context.getPackageManager();
                        ResolveInfo handler = pm.resolveActivity(Objects.requireNonNull(confirm), PackageManager.MATCH_SYSTEM_ONLY);
                        ApkPolicy.require(handler != null && (handler.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0,
                                "Android installer confirmation unavailable");
                        confirm.setClassName(handler.activityInfo.packageName, handler.activityInfo.name);
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    }
                    catch (RuntimeException unavailable) { result.completeExceptionally(unavailable); }
                } else result.complete(status);
            }
        };
        context.registerReceiver(receiver, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED);
        try (var session = installer.openSession(id)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new java.security.DigestInputStream(Files.newInputStream(signed.toPath()), digest);
                 OutputStream out = session.openWrite("base.apk", 0, signed.length())) {
                in.transferTo(out);
                session.fsync(out);
            }
            ApkPolicy.require(approvedDigest.equals(HexFormat.of().formatHex(digest.digest())), "Approved APK changed");
            Intent report = new Intent(action).setPackage(context.getPackageName());
            var pending = PendingIntent.getBroadcast(context, id, report, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_CANCEL_CURRENT);
            session.commit(pending.getIntentSender());
            int status = result.get(3, TimeUnit.MINUTES);
            ApkPolicy.require(status == PackageInstaller.STATUS_SUCCESS, "Android install status " + status);
            committed = true;
        } finally {
            context.unregisterReceiver(receiver);
            if (!committed) installer.abandonSession(id);
        }
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
}
