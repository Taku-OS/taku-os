package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/** Android side of a figurine offer: the island card, the APK label, the installer and the launch. */
final class FigurineReadyIsland implements FigurineOffer.Host {
    private static final String TAG = "TakuFigurine";
    private static final int ID = 2808;
    private static final String CHANNEL = "codex_tasks";
    private static final String DISMISS = "org.agentos.assistant.FIGURINE_DISMISS";
    static final String EXTRA_PACKAGE = "package", EXTRA_OWNER = "owner";
    private static final Uri INSTALLER = Uri.parse("content://org.agentos.localinstaller");
    // SystemUI files a posted notification as an island activity on its own threads.
    private static final long ISLAND_ACCEPT_MS = 4_000, ISLAND_POLL_MS = 150;
    // One install at a time, as the installer itself accepts; a View tap returns at once.
    private static final ExecutorService INSTALLS = Executors.newSingleThreadExecutor();
    private final Context context;

    FigurineReadyIsland(Context context) {
        this.context = context.getApplicationContext();
    }

    static JSONObject delivery(Context context, JSONObject request) throws Exception {
        return FigurineOffer.delivery(new FigurineReadyIsland(context), request);
    }

    static JSONObject offer(Context context, JSONObject request) throws Exception {
        return FigurineOffer.offer(new FigurineReadyIsland(context), FigurineOffer.READY, request);
    }

    static void view(Context context, Intent intent) {
        FigurineOffer.App app;
        try {
            app = FigurineOffer.App.of(intent.getStringExtra(EXTRA_PACKAGE), intent.getStringExtra(EXTRA_OWNER));
        } catch (IOException invalid) {
            Log.w(TAG, "Ignored an invalid figurine offer", invalid);
            return;
        }
        FigurineReadyIsland host = new FigurineReadyIsland(context);
        INSTALLS.execute(() -> FigurineOffer.view(host, FigurineOffer.READY, app));
    }

    static boolean receive(Context context, Intent intent) {
        if (!DISMISS.equals(intent.getAction())) return false;
        try {
            FigurineOffer.App app = FigurineOffer.App.of(intent.getStringExtra(EXTRA_PACKAGE), null);
            FigurineOffer.dismiss(new FigurineReadyIsland(context), FigurineOffer.READY, app);
        } catch (IOException invalid) {
            Log.w(TAG, "Ignored an invalid figurine dismissal", invalid);
        }
        return true;
    }

    // The label comes from the APK itself, so the card names exactly what View installs.
    @Override public String label(File apk, String packageName) throws IOException {
        PackageManager manager = context.getPackageManager();
        PackageInfo info = manager.getPackageArchiveInfo(apk.getPath(), 0);
        if (info == null || info.applicationInfo == null || !packageName.equals(info.packageName))
            throw new IOException("FIGURINE_APP_INVALID");
        info.applicationInfo.sourceDir = info.applicationInfo.publicSourceDir = apk.getPath();
        return info.applicationInfo.loadLabel(manager).toString();
    }

    @Override public void requireDelivery() throws IOException {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled() || channel(manager).getImportance() == NotificationManager.IMPORTANCE_NONE)
            throw new IOException("FIGURINE_NOTIFICATIONS_OFF");
        JSONObject island = canShowIsland();
        if (!island.optBoolean("ok") || !island.optBoolean("customAllowed")) throw new IOException("FIGURINE_ISLAND_UNAVAILABLE");
        if (!island.optBoolean("enabled")) throw new IOException("FIGURINE_ISLAND_OFF");
    }

    private JSONObject canShowIsland() {
        return DiningFollowupIsland.island(context, "canShowIsland", context.getPackageName());
    }

    private static NotificationChannel channel(NotificationManager manager) {
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        if (channel != null) return channel;
        channel = new NotificationChannel(CHANNEL, "Taku phone task", NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
        return channel;
    }

    @Override public boolean post(FigurineOffer.App app, FigurineOffer.Card card) throws Exception {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        channel(manager);
        // The identifier keeps each package's one-shot actions apart.
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT;
        Intent viewIntent = new Intent(context, FigurineViewActivity.class).setIdentifier(app.packageName())
                .putExtra(EXTRA_PACKAGE, app.packageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (app.owner() != null) viewIntent.putExtra(EXTRA_OWNER, app.owner());
        PendingIntent view = PendingIntent.getActivity(context, 0, viewIntent, flags);
        PendingIntent dismiss = PendingIntent.getBroadcast(context, 0, new Intent(context, TaskNotificationReceiver.class)
                .setAction(DISMISS).setIdentifier(app.packageName()).putExtra(EXTRA_PACKAGE, app.packageName()), flags);
        Notification.Action primary = new Notification.Action.Builder((Icon) null, card.view(), view).build();
        Notification.Action secondary = new Notification.Action.Builder((Icon) null, card.dismiss(), dismiss).build();
        Bundle actions = new Bundle();
        actions.putParcelable("view", primary);
        actions.putParcelable("dismiss", secondary);
        JSONObject payload = card.payload();
        Bundle extras = new Bundle();
        extras.putString(DiningFollowupIsland.EXTRA, payload.toString());
        extras.putBundle("taku.island.actions", actions);
        Notification notification = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(card.title()).setContentText(card.body())
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true).setOnlyAlertOnce(true).setTimeoutAfter(payload.getLong("timeoutS") * 1000)
                .setContentIntent(view).setDeleteIntent(dismiss)
                .addAction(primary).addAction(secondary).addExtras(extras).build();
        manager.notify(app.packageName(), ID, notification);
        if (!shownOnIsland(app.packageName())) return false;
        DiningFollowupIsland.expand(context, app.packageName(), ID, () -> true);
        return true;
    }

    /** Whether SystemUI holds the card as an active island activity while the island is on. */
    private boolean shownOnIsland(String tag) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + ISLAND_ACCEPT_MS;
        while (true) {
            String key = DiningFollowupIsland.notificationKey(context, tag, ID);
            JSONObject activity = key == null ? null
                    : DiningFollowupIsland.island(context, "get", key).optJSONObject("activity");
            if (activity != null && activity.optBoolean("active"))
                return canShowIsland().optBoolean("enabled");
            if (SystemClock.elapsedRealtime() >= deadline) return false;
            Thread.sleep(ISLAND_POLL_MS);
        }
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
        Log.w(TAG, "Could not install " + packageName, failure);
    }
}
