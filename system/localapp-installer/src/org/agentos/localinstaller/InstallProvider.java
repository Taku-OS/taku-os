package org.agentos.localinstaller;

import android.app.PendingIntent;
import android.content.*;
import android.content.pm.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;

import org.agentos.surfaces.SurfaceSpec;
import org.agentos.surfaces.client.SurfaceClient;
import java.io.*;
import java.nio.charset.StandardCharsets;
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
        final int callerUid;
        final String requestedPackage;
        final CompletableFuture<Boolean> approval = new CompletableFuture<>();
        volatile String state = "uploading";
        volatile String error = "";
        /** For a failed job: APPROVAL_TIMEOUT, APPROVAL_FAILED or INSTALL_FAILED. */
        volatile String code = "";
        volatile String packageName = "";
        final long created = SystemClock.elapsedRealtime();
        int received;
        Job(int callerUid, String requestedPackage) {
            this.callerUid = callerUid;
            this.requestedPackage = requestedPackage;
        }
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

    private void checkCaller(int uid) {
        ApkPolicy.checkCaller(uid, getContext().getPackageManager().checkSignatures(
                android.os.Process.SYSTEM_UID, uid) == PackageManager.SIGNATURE_MATCH);
    }

    private File staging() {
        return new File(getContext().getNoBackupFilesDir(), "staging");
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        checkCaller(uid);
        if ("check".equals(method)) {
            Bundle result = new Bundle();
            result.putBoolean("ready", true);
            return result;
        }
        if ("begin".equals(method)) {
            if (latest != null && SystemClock.elapsedRealtime() - latest.created > 60000) expireUpload(latest);
            // The code is the message: a caller tells a busy installer from a refused request by it.
            if (latest != null && !Set.of("installed", "failed", "cancelled").contains(latest.state))
                throw new IllegalStateException("INSTALLER_BUSY");
            String owner = extras == null ? "legacy" : extras.getString("owner", "legacy");
            ApkPolicy.require(owner != null && owner.matches("[a-zA-Z0-9_.:/-]{1,256}"), "Invalid install owner");
            // A caller that names the package it means gets that package or nothing.
            boolean named = extras != null && extras.containsKey("package");
            String requested = ApkPolicy.requestedPackage(named, named ? extras.getString("package") : null);
            Job job = new Job(uid, requested);
            try {
                Files.createDirectories(staging().toPath(), PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
                createPrivateFile(ownerFile(job));
                Files.write(ownerFile(job).toPath(), owner.getBytes(StandardCharsets.UTF_8));
                createPrivateFile(unsigned(job));
            } catch (IOException failure) {
                ownerFile(job).delete();
                throw new IllegalStateException("Cannot stage installation", failure);
            }
            requests.put(job.id, job);
            latest = job;
            main.postDelayed(() -> expireUpload(job), 60000);
            Bundle result = new Bundle();
            result.putString("id", job.id);
            return result;
        }
        Job job = requests.get(arg);
        ApkPolicy.require(job != null && job.callerUid == uid, "Unknown install request");
        if ("status".equals(method)) {
            Bundle result = new Bundle();
            result.putString("state", job.state);
            result.putString("error", job.error);
            result.putString("code", job.code);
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
                fail(job, ApprovalDecision.INSTALL_FAILED, "Cannot write APK");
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

    private File ownerFile(Job job) { return new File(staging(), job.id + ".owner"); }

    private File unsigned(Job job) { return new File(staging(), job.id + ".unsigned.apk"); }

    /** An upload left unfinished is the caller's failure, never the user declining. */
    private synchronized void expireUpload(Job job) {
        if (job.state.equals("uploading")) {
            unsigned(job).delete();
            fail(job, ApprovalDecision.INSTALL_FAILED, "Upload expired");
            retire(job);
        }
    }

    private static void fail(Job job, String code, String error) {
        job.error = error;
        job.code = code;
        job.state = "failed";
    }

    private void retire(Job job) {
        ownerFile(job).delete();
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
            ApkPolicy.checkRequested(job.requestedPackage, build.packageName);
            DeviceIdentity identity = DeviceIdentity.load();
            PackageManager pm = context.getPackageManager();
            PackageInfo previous = ApkPolicy.checkInstalled(pm, build, identity.certificate());
            createPrivateFile(signed);
            ApkPolicy.sign(raw, signed, identity);
            ApkPolicy.verify(signed, identity.certificate(), Build.VERSION.SDK_INT);
            PackageInfo info = ApkPolicy.inspect(context, signed);
            ApkPolicy.require(info.packageName.equals(build.packageName) && info.getLongVersionCode() == build.getLongVersionCode(),
                    "Package changed during signing");
            job.packageName = info.packageName;
            String digest = digest(signed);
            String owner = new String(Files.readAllBytes(ownerFile(job).toPath()), StandardCharsets.UTF_8);
            SharedPreferences owners = context.getSharedPreferences("local-app-owners", Context.MODE_PRIVATE);
            String previousDigest = previous == null ? "" : digest(new File(previous.applicationInfo.sourceDir));
            String previousOwner = owners.getString(info.packageName + "/" + previousDigest, null);
            SurfaceSpec card = InstallApproval.card(pm, job.id, info, digest, previous, owner, previousOwner);
            job.state = "waiting_for_user";
            main.post(() -> showApproval(job, card));
            if (!ApprovalDecision.await(job.approval, 3, TimeUnit.MINUTES)) {
                job.state = "cancelled";
                return;
            }
            job.state = "installing";
            PackageInfo current = ApkPolicy.checkInstalled(pm, info, identity.certificate());
            ApkPolicy.require(previous == null ? current == null : current != null
                    && previous.firstInstallTime == current.firstInstallTime
                    && previousDigest.equals(digest(new File(current.applicationInfo.sourceDir))),
                    "Installed app changed after approval");
            // Bind the owner to the exact candidate bytes before commit. A failed install still
            // resolves the previous digest, and process death after commit retains the new owner.
            String prefix = info.packageName + "/";
            SharedPreferences.Editor records = owners.edit();
            for (String key : owners.getAll().keySet()) {
                if (key.startsWith(prefix) && !key.equals(prefix + previousDigest)) records.remove(key);
            }
            ApkPolicy.require(records.putString(prefix + digest, owner).commit(), "Cannot record install owner");
            install(context, signed, info, digest);
            PackageInfo installed = context.getPackageManager().getPackageInfo(info.packageName, 0);
            ApkPolicy.require(installed.getLongVersionCode() == info.getLongVersionCode()
                    && digest.equals(digest(new File(installed.applicationInfo.sourceDir))), "Installed APK differs from the approved build");
            job.state = "installed";
        } catch (Exception failure) {
            fail(job, ApprovalDecision.code(failure),
                    failure.getClass().getSimpleName() + ": " + Objects.toString(failure.getMessage(), "Installation failed"));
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

    private void showApproval(Job job, SurfaceSpec spec) {
        class Card implements SurfaceClient.Listener {
            final SurfaceClient client = new SurfaceClient(getContext(), this);
            @Override public void onConnected() {
                if (job.approval.isDone()) return;
                try {
                    client.publish(spec);
                } catch (Exception unavailable) { job.approval.completeExceptionally(unavailable); }
            }
            @Override public void onEvent(String type, String id, long revision, String value) {
                if (job.id.equals(id)) ApprovalDecision.settle(job.approval, type, revision, value);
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

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        if (!uri.equals(Uri.parse("content://org.agentos.localinstaller/signer"))) throw new UnsupportedOperationException();
        checkCaller(Binder.getCallingUid());
        try {
            var cursor = new android.database.MatrixCursor(new String[]{"certificate"});
            cursor.addRow(new Object[]{DeviceIdentity.publicCertificate()});
            return cursor;
        } catch (java.security.GeneralSecurityException | IOException unavailable) {
            throw new IllegalStateException("Signing identity unavailable", unavailable);
        }
    }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
}
