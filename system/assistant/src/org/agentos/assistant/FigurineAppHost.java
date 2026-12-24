package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentProviderClient;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.util.Base64;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/** Android side of figurine apps: island notices, app labels and icons, the installer and the launch. */
final class FigurineAppHost implements FigurineApp.Host {
    private static final String TAG = "TakuFigurine";
    private static final int ID = 2808;
    private static final String CHANNEL = "codex_tasks";
    private static final String DISMISS = "org.agentos.assistant.FIGURINE_DISMISS";
    private static final String EXTRA_PACKAGE = "package";
    private static final Uri INSTALLER = Uri.parse("content://org.agentos.localinstaller");
    private static final int COVER_PX = 144;
    private final Context context;

    FigurineAppHost(Context context) {
        this.context = context.getApplicationContext();
    }

    static JSONObject remind(Context context, JSONObject request) throws Exception {
        return FigurineApp.VIEWS.remind(new FigurineAppHost(context), FigurineApp.READY, request);
    }

    static JSONObject read(Context context, JSONObject request) throws Exception {
        return FigurineApp.VIEWS.read(new FigurineAppHost(context), FigurineApp.READY, request);
    }

    static JSONObject island(Context context, JSONObject request) throws Exception {
        return FigurineApp.VIEWS.island(new FigurineAppHost(context), FigurineApp.READY, request);
    }

    /** The chat card's View: {package} once it has started or joined the app's View, else the failure's code. */
    static JSONObject view(Context context, JSONObject request) throws Exception {
        String packageName = FigurinePackage.of(request);
        FigurineApp.VIEWS.view(new FigurineAppHost(context), FigurineApp.READY, packageName);
        return new JSONObject().put("package", packageName);
    }

    /** The island's View (or Retry), handed off the main thread. */
    static void view(Context context, Intent intent) {
        try {
            FigurineApp.VIEWS.viewFromIsland(new FigurineAppHost(context), FigurineApp.READY, FigurinePackage.require(intent.getStringExtra(EXTRA_PACKAGE)));
        } catch (IOException invalid) {
            Log.w(TAG, "Ignored an invalid figurine View", invalid);
        }
    }

    /** The island's Dismiss closes its notice for good; the app stays available to View. */
    static boolean receive(Context context, Intent intent) {
        if (!DISMISS.equals(intent.getAction())) return false;
        try {
            FigurineApp.VIEWS.dismiss(new FigurineAppHost(context), FigurineApp.READY, FigurinePackage.require(intent.getStringExtra(EXTRA_PACKAGE)));
        } catch (IOException invalid) {
            Log.w(TAG, "Ignored an invalid figurine dismissal", invalid);
        }
        return true;
    }

    @Override public FigurineApp.Card card(String packageName, File apk, boolean includeCover) {
        PackageManager manager = context.getPackageManager();
        PackageInfo info;
        try {
            info = apk == null ? manager.getPackageInfo(packageName, 0) : manager.getPackageArchiveInfo(apk.getPath(), 0);
        } catch (PackageManager.NameNotFoundException absent) {
            return null;
        }
        if (info == null || info.applicationInfo == null) return null;
        ApplicationInfo app = info.applicationInfo;
        // Resources of an uninstalled APK resolve from its own file.
        if (apk != null) app.sourceDir = app.publicSourceDir = apk.getPath();
        return new FigurineApp.Card(info.packageName, app.loadLabel(manager).toString(), includeCover ? cover(app) : null);
    }

    private String cover(ApplicationInfo app) {
        try {
            byte[] png = AppIcons.png(app.loadIcon(context.getPackageManager()), COVER_PX);
            return "data:image/png;base64," + Base64.encodeToString(png, Base64.NO_WRAP);
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static void ensureChannel(NotificationManager manager) {
        if (manager.getNotificationChannel(CHANNEL) != null) return;
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Taku phone task", NotificationManager.IMPORTANCE_LOW));
    }

    /** The figurine's one island notification: its reminder, or a View's failure with Retry. Either replaces the other. */
    @Override public void post(String packageName, FigurineApp.Notice notice, BooleanSupplier current, Consumer<Boolean> expanded) throws Exception {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        ensureChannel(manager);
        // The identifier keeps each package's one-shot actions apart.
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT;
        PendingIntent dismiss = PendingIntent.getBroadcast(context, 0, new Intent(context, TaskNotificationReceiver.class)
                .setAction(DISMISS).setIdentifier(packageName).putExtra(EXTRA_PACKAGE, packageName), flags);
        Notification.Action secondary = new Notification.Action.Builder((Icon) null, notice.dismiss(), dismiss).build();
        Bundle actions = new Bundle();
        actions.putParcelable("dismiss", secondary);
        JSONObject payload = notice.payload();
        Bundle extras = new Bundle();
        extras.putString(DiningFollowupIsland.EXTRA, payload.toString());
        extras.putBundle("taku.island.actions", actions);
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_taku)
                .setColor(context.getColor(R.color.taku_brand))
                .setContentTitle(notice.title()).setContentText(notice.body())
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true).setOnlyAlertOnce(true).setTimeoutAfter(payload.getLong("timeoutS") * 1000);
        if (notice.view() != null) {
            PendingIntent view = PendingIntent.getActivity(context, 0, new Intent(context, FigurineViewActivity.class)
                    .setIdentifier(packageName).putExtra(EXTRA_PACKAGE, packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags);
            Notification.Action primary = new Notification.Action.Builder((Icon) null, notice.view(), view).build();
            actions.putParcelable("view", primary);
            builder.setContentIntent(view).addAction(primary);
        }
        manager.notify(packageName, ID, builder.addAction(secondary).addExtras(extras).build());
        DiningFollowupIsland.expand(context, packageName, ID, current, expanded);
    }

    @Override public void cancel(String packageName) {
        context.getSystemService(NotificationManager.class).cancel(packageName, ID);
    }

    @Override public String installedVersion(String packageName) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(packageName, 0);
            return info.getLongVersionCode() + "/" + info.lastUpdateTime;
        } catch (PackageManager.NameNotFoundException absent) {
            return null;
        }
    }

    @Override public LocalAppUpload.Result install(File apk, String owner, String packageName) throws Exception {
        try (FileChannel staged = FileChannel.open(apk.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             ContentProviderClient installer = connectInstaller()) {
            return LocalAppUpload.submit(installer::call,
                    staged, owner, packageName, name -> Log.i(TAG, "Waiting for the user to approve " + name));
        }
    }

    // Android can drop a cached installer on its first call after freezing it. Reconnect only
    // during the read-only check. Never replay an upload or an approval after a Binder failure.
    private ContentProviderClient connectInstaller() throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            ContentProviderClient client = context.getContentResolver().acquireUnstableContentProviderClient(INSTALLER);
            if (client == null) throw new IOException("Local installer unavailable");
            try {
                Bundle check = client.call("check", null, null);
                if (check != null && check.getBoolean("ready")) return client;
            } catch (DeadObjectException gone) {
                // The resolver invalidated this client. Acquire the new instance below.
            } catch (Exception failure) {
                client.close();
                throw failure;
            }
            client.close();
        }
        throw new IOException("Local installer unavailable");
    }

    @Override public void open(String packageName) throws IOException {
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(packageName);
        if (launch == null) throw new IOException("Installed figurine has no launcher entry");
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override public void failed(String packageName, Exception failure) {
        Log.w(TAG, "Could not open " + packageName, failure);
    }
}
