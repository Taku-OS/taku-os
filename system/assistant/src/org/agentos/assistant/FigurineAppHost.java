package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/** Android side of figurine apps: the island reminder, app labels and icons, the installer and the launch. */
final class FigurineAppHost implements FigurineApp.Host {
    private static final String TAG = "TakuFigurine";
    private static final int ID = 2808;
    private static final String CHANNEL = "codex_tasks";
    private static final String DISMISS = "org.agentos.assistant.FIGURINE_DISMISS";
    private static final String EXTRA_PACKAGE = "package";
    private static final Uri INSTALLER = Uri.parse("content://org.agentos.localinstaller");
    private static final int COVER_PX = 144;
    // One install at a time, as the installer itself accepts; a View returns at once.
    private static final ExecutorService INSTALLS = Executors.newSingleThreadExecutor();
    private final Context context;

    FigurineAppHost(Context context) {
        this.context = context.getApplicationContext();
    }

    static JSONObject remind(Context context, JSONObject request) throws Exception {
        return FigurineApp.remind(new FigurineAppHost(context), FigurineApp.READY, request);
    }

    static JSONObject read(Context context, JSONObject request) throws Exception {
        return FigurineApp.read(new FigurineAppHost(context), FigurineApp.READY, request);
    }

    /** The chat card's View: queued once there is an app to open, else FIGURINE_APP_MISSING. */
    static JSONObject view(Context context, JSONObject request) throws Exception {
        FigurineAppHost host = new FigurineAppHost(context);
        String packageName = FigurineApp.packageName(request);
        FigurineApp.requireAvailable(host, FigurineApp.READY, packageName);
        view(host, packageName);
        return new JSONObject().put("package", packageName);
    }

    /** The island's View. */
    static void view(Context context, Intent intent) {
        try {
            view(new FigurineAppHost(context), FigurineApp.packageName(intent.getStringExtra(EXTRA_PACKAGE)));
        } catch (IOException invalid) {
            Log.w(TAG, "Ignored an invalid figurine View", invalid);
        }
    }

    private static void view(FigurineAppHost host, String packageName) {
        INSTALLS.execute(() -> FigurineApp.view(host, FigurineApp.READY, packageName));
    }

    /** The island's Dismiss closes the reminder only; the app stays available to View. */
    static boolean receive(Context context, Intent intent) {
        if (!DISMISS.equals(intent.getAction())) return false;
        try {
            new FigurineAppHost(context).cancel(FigurineApp.packageName(intent.getStringExtra(EXTRA_PACKAGE)));
        } catch (IOException invalid) {
            Log.w(TAG, "Ignored an invalid figurine dismissal", invalid);
        }
        return true;
    }

    @Override public String label(String packageName, File apk) throws IOException {
        return application(packageName, apk).loadLabel(context.getPackageManager()).toString();
    }

    @Override public String cover(String packageName, File apk) {
        try {
            byte[] png = AppIcons.png(application(packageName, apk).loadIcon(context.getPackageManager()), COVER_PX);
            return "data:image/png;base64," + Base64.encodeToString(png, Base64.NO_WRAP);
        } catch (Exception unreadable) {
            return null;
        }
    }

    private ApplicationInfo application(String packageName, File apk) throws IOException {
        PackageManager manager = context.getPackageManager();
        if (apk == null) {
            try {
                return manager.getApplicationInfo(packageName, 0);
            } catch (PackageManager.NameNotFoundException absent) {
                throw new IOException("FIGURINE_APP_MISSING");
            }
        }
        PackageInfo info = manager.getPackageArchiveInfo(apk.getPath(), 0);
        if (info == null || info.applicationInfo == null || !packageName.equals(info.packageName))
            throw new IOException("FIGURINE_APP_INVALID");
        // Resources of an uninstalled APK resolve from its own file.
        info.applicationInfo.sourceDir = info.applicationInfo.publicSourceDir = apk.getPath();
        return info.applicationInfo;
    }

    private static void ensureChannel(NotificationManager manager) {
        if (manager.getNotificationChannel(CHANNEL) != null) return;
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Taku phone task", NotificationManager.IMPORTANCE_LOW));
    }

    @Override public void remind(String packageName, FigurineApp.Reminder reminder) throws Exception {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        ensureChannel(manager);
        // The identifier keeps each package's one-shot actions apart.
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT;
        PendingIntent view = PendingIntent.getActivity(context, 0, new Intent(context, FigurineViewActivity.class)
                .setIdentifier(packageName).putExtra(EXTRA_PACKAGE, packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags);
        PendingIntent dismiss = PendingIntent.getBroadcast(context, 0, new Intent(context, TaskNotificationReceiver.class)
                .setAction(DISMISS).setIdentifier(packageName).putExtra(EXTRA_PACKAGE, packageName), flags);
        Notification.Action primary = new Notification.Action.Builder((Icon) null, reminder.view(), view).build();
        Notification.Action secondary = new Notification.Action.Builder((Icon) null, reminder.dismiss(), dismiss).build();
        Bundle actions = new Bundle();
        actions.putParcelable("view", primary);
        actions.putParcelable("dismiss", secondary);
        JSONObject payload = reminder.payload();
        Bundle extras = new Bundle();
        extras.putString(DiningFollowupIsland.EXTRA, payload.toString());
        extras.putBundle("taku.island.actions", actions);
        Notification notification = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(reminder.title()).setContentText(reminder.body())
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true).setOnlyAlertOnce(true).setTimeoutAfter(payload.getLong("timeoutS") * 1000)
                .setContentIntent(view)
                .addAction(primary).addAction(secondary).addExtras(extras).build();
        manager.notify(packageName, ID, notification);
        DiningFollowupIsland.expand(context, packageName, ID, () -> true);
    }

    @Override public void cancel(String packageName) {
        context.getSystemService(NotificationManager.class).cancel(packageName, ID);
    }

    @Override public boolean installed(String packageName) {
        try {
            context.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException absent) {
            return false;
        }
    }

    @Override public LocalAppUpload.Result install(File apk, String owner) throws Exception {
        return LocalAppUpload.submit((method, arg, extras) -> context.getContentResolver().call(INSTALLER, method, arg, extras),
                apk, owner, name -> Log.i(TAG, "Waiting for the user to approve " + name));
    }

    @Override public void open(String packageName) {
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(packageName);
        if (launch == null) {
            Log.w(TAG, "Installed figurine has no launcher entry: " + packageName);
            return;
        }
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override public void failed(String packageName, Exception failure) {
        Log.w(TAG, "Could not open " + packageName, failure);
    }
}
