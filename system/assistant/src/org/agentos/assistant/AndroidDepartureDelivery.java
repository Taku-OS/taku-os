package org.agentos.assistant;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import org.json.*;

final class AndroidDepartureDelivery implements DepartureDelivery {
    private final Context context;
    private static final String CHANNEL = "calendar_departure";
    AndroidDepartureDelivery(Context context) { this.context = context; }
    private JSONObject feed(String method, JSONObject input) throws Exception {
        Bundle reply = context.getContentResolver().call(Uri.parse("content://org.agentos.agent.home-feed"), method, input.toString(), null);
        if (reply == null) throw new IllegalStateException("DEPARTURE_FEED_UNAVAILABLE");
        JSONObject answer = new JSONObject(reply.getString("result", "{}"));
        if (!answer.optBoolean("ok")) throw new IllegalStateException("DEPARTURE_FEED_" + answer.optString("code", "ERROR"));
        return answer.getJSONObject("result");
    }
    public void card(JSONObject state) throws Exception { feed("feed/publish", new JSONObject().put("card", DepartureCard.build(state))); }
    public void retract(long eventId) throws Exception {
        try { feed("feed/retract", new JSONObject().put("id", DepartureCard.id(eventId))); }
        catch (IllegalStateException failure) {
            if (!"DEPARTURE_FEED_NOT_FOUND".equals(failure.getMessage())) throw failure;
        }
        context.getSystemService(NotificationManager.class).cancel(DepartureCard.id(eventId), 1);
    }
    public boolean dismissed(long eventId) throws Exception {
        JSONArray removed = feed("feed/list", new JSONObject()).optJSONArray("removed");
        if (removed != null) for (int i = 0; i < removed.length(); i++) if (DepartureCard.id(eventId).equals(removed.optString(i))) return true;
        return false;
    }
    public JSONObject publish(JSONObject state) throws Exception {
        JSONObject event = state.getJSONObject("event");
        return NativeClient.exchange(new JSONObject().put("op", "proactiveEvents").put("action", "publish")
                .put("source", "travel_departure").put("matchKey", Long.toString(event.getLong("eventId")))
                .put("dedupeKey", state.getString("generation"))
                .put("payload", new JSONObject().put("event", event).put("route", state.getJSONObject("route"))
                        .put("leaveAt", state.getLong("leaveAt")).put("cardId", DepartureCard.id(event.getLong("eventId")))), 5000);
    }
    public void notify(JSONObject state) throws Exception {
        JSONObject event = state.getJSONObject("event"), route = state.getJSONObject("route");
        long eventId = event.getLong("eventId");
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Calendar departure", NotificationManager.IMPORTANCE_HIGH));
        Intent maps = new Intent(Intent.ACTION_VIEW, Uri.parse(DepartureCard.maps(route))).setPackage("com.google.android.apps.maps");
        PendingIntent open = PendingIntent.getActivity(context, 0, maps.setData(Uri.parse(DepartureCard.maps(route) + "&taku_event=" + eventId)), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle("Time to leave · " + event.getString("title"))
                .setContentText(event.getString("location") + " · " + (long) Math.ceil(route.getLong("durationMs") / 60000.0) + " min drive")
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true)
                .setTimeoutAfter(Math.max(1, event.getLong("start") - System.currentTimeMillis())).build();
        // Android identifies notifications by (tag,id); the event-specific tag is collision-free even for 64-bit IDs.
        manager.notify(DepartureCard.id(eventId), 1, notification);
    }
}
