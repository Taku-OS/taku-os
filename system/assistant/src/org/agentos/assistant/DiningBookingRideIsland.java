package org.agentos.assistant;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;

import org.json.*;

/** Publishes the Uber preparation offer with its native actions. */
final class DiningBookingRideIsland {
    static final String ACTION = "org.agentos.assistant.DINING_RIDE_ISLAND";
    private static final String TAG = "taku-dining-ride";
    private static final int ID = 2807;
    private static volatile Publication publication;
    private static boolean restored;

    private record Publication(String id, String key, String payload, String dispatchCursor) {
        boolean automatic() {
            return dispatchCursor != null;
        }

        boolean sameCard(Publication previous) {
            return previous != null
                    && id.equals(previous.id)
                    && key.equals(previous.key)
                    && payload.equals(previous.payload);
        }
    }

    static synchronized void show(Context c, JSONObject e) throws Exception {
        publish(c, e, null);
    }

    static synchronized boolean showAutomatically(Context c, JSONObject e) throws Exception {
        return e.opt("calendarDispatchCursor") instanceof String cursor
                && !cursor.isBlank()
                && publish(c, e, cursor);
    }

    static boolean isShowingAutomatically(JSONObject e) {
        Publication current = publication;
        return current != null
                && current.automatic()
                && current.id().equals(e.opt("id"))
                && current.key().equals(e.opt("key"))
                && current.dispatchCursor().equals(e.opt("calendarDispatchCursor"));
    }

    private static boolean publish(Context c, JSONObject e, String dispatchCursor) throws Exception {
        if (DiningRideInputActivity.isShowing()) return false;
        JSONObject meal = e.getJSONObject("meal");
        String title = "Take an Uber to dinner?";
        String body =
                meal.getString("restaurant")
                        + "\n"
                        + DiningBookingRideUi.when(meal)
                        + " · "
                        + meal.getString("zone")
                        + "\n"
                        + "Confirm your pickup address and departure time. Place the order in"
                        + " Uber.";
        String phase = e.optString("phase");
        if (phase.equals("failed"))
            body += "\nPreparation did not start. Your entered plan is saved.";
        if (phase.equals("collecting_input") || phase.equals("input_ready"))
            body += "\nContinue your saved pickup and departure form.";
        if (phase.equals("input_cancelled"))
            body += "\nNo preparation was started. Your draft is saved.";
        if (phase.equals("ended"))
            body +=
                    "\n"
                            + "The previous attempt ended. Existing Uber orders are not verified."
                            + " Review before preparing again.";
        JSONArray actions = new JSONArray().put("confirm").put("edit").put("dismiss");
        JSONObject payload = DiningFollowupIsland.payload(title, body, actions, "edit");
        Publication next =
                new Publication(e.getString("id"), e.getString("key"), payload.toString(), dispatchCursor);
        Publication previous = publication;
        boolean sameCard = next.sameCard(previous);
        // An automatic refresh of the same card must not take over an explicit opening.
        if (next.automatic() && (next.equals(previous) || sameCard && !previous.automatic())) return true;
        if (!sameCard) notify(c, e, title, body, next.payload());
        publication = next;
        DiningFollowupIsland.expand(c, TAG, ID, () -> publication == next);
        return true;
    }

    private static void notify(Context c, JSONObject e, String title, String body, String payload)
            throws Exception {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(
                new NotificationChannel(
                        "codex_tasks", "Taku phone task", NotificationManager.IMPORTANCE_LOW));
        Notification.Builder n =
                new Notification.Builder(c, "codex_tasks")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle(title)
                        .setContentText(body)
                        .setCategory(Notification.CATEGORY_SERVICE)
                        .setOnlyAlertOnce(true)
                        .setOngoing(true);
        Bundle mapped = new Bundle();
        for (String action : new String[] {"confirm", "edit", "dismiss"}) {
            String label =
                    action.equals("confirm")
                            ? "Confirm"
                            : action.equals("edit") ? "Edit" : "Dismiss";
            Notification.Action button =
                    new Notification.Action.Builder(
                                    (android.graphics.drawable.Icon) null,
                                    label,
                                    decision(c, e, action))
                            .build();
            mapped.putParcelable(action, button);
            n.addAction(button);
        }
        n.setContentIntent(decision(c, e, "edit"));
        Bundle extras = new Bundle();
        extras.putString(DiningFollowupIsland.EXTRA, payload);
        extras.putBundle("taku.island.actions", mapped);
        n.addExtras(extras);
        manager.notify(TAG, ID, n.build());
    }

    private static PendingIntent decision(Context c, JSONObject e, String action) throws Exception {
        Intent intent =
                new Intent(c, TaskNotificationReceiver.class)
                        .setAction(ACTION)
                        .setData(
                                new Uri.Builder()
                                        .scheme("taku-ride")
                                        .authority(action)
                                        .appendPath(e.getString("id"))
                                        .appendPath(e.getString("key"))
                                        .build())
                        .putExtra("watchId", e.getString("watchId"))
                        .putExtra("key", e.getString("key"))
                        .putExtra("action", action);
        return PendingIntent.getBroadcast(
                c, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static boolean receive(BroadcastReceiver receiver, Context c, Intent intent) {
        if (!ACTION.equals(intent.getAction())) return false;
        var pending = receiver.goAsync();
        DiningBookingRide.IO.execute(
                () -> {
                    try {
                        DiningBookingRide.call(
                                c,
                                "dining/poll/ride-respond",
                                new JSONObject()
                                        .put("id", intent.getStringExtra("watchId"))
                                        .put("key", intent.getStringExtra("key"))
                                        .put("action", intent.getStringExtra("action")));
                    } catch (Exception rejected) {
                        android.util.Log.w(
                                "TakuDining", "Ride action rejected: " + rejected.getMessage());
                    } finally {
                        if (pending != null) pending.finish();
                    }
                });
        return true;
    }

    static synchronized void clearRetainedNotification(Context c) {
        if (restored) return;
        try {
            // Android can retain the notification after the publisher process exits.
            if (publication == null) hide(c);
            restored = true;
        } catch (RuntimeException unavailable) {
            android.util.Log.w("TakuDining", "Retained ride notification could not be cleared");
        }
    }

    static synchronized void hideAutomatic(Context c) {
        if (publication != null && publication.automatic()) hide(c);
    }

    static synchronized void hide(Context c) {
        publication = null;
        c.getSystemService(NotificationManager.class).cancel(TAG, ID);
    }
}
