// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.common;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.List;

/** Publishes data/actions through main's notification/island contract; owns no camera or business state. */
public final class IslandPublisher {
    public record Action(String id, String label, PendingIntent intent) {
        public Action {
            if (id == null || !id.matches("[a-z][a-z0-9_]{0,31}") || label == null
                    || label.isBlank() || label.length() > 80 || intent == null)
                throw new IllegalArgumentException("invalid_notification_action");
        }
    }

    private final Context context;
    private final String channelId;

    public IslandPublisher(Context context, String channelId, String channelName) {
        if (context == null || channelId == null || channelId.isBlank() || channelName == null || channelName.isBlank())
            throw new IllegalArgumentException("invalid_notification_channel");
        this.context = context.getApplicationContext();
        this.channelId = channelId;
        NotificationManager manager = this.context.getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(new NotificationChannel(channelId, channelName,
                NotificationManager.IMPORTANCE_DEFAULT));
    }

    /** Quiet ongoing updates show progress. Alerting ongoing updates ask the user to choose an action. */
    public boolean post(String id, String compact, String title, String body, boolean ongoing,
            List<Action> actions, String primaryActionId, PendingIntent open, boolean alert) {
        return post(id, compact, title, body, ongoing, actions, primaryActionId, open, alert, null);
    }

    /** Swiping away a LIVE reminder may dismiss the attempt, never start or retry it. */
    public boolean post(String id, String compact, String title, String body, boolean ongoing,
            List<Action> actions, String primaryActionId, PendingIntent open, boolean alert, String deleteActionId) {
        if (id == null || id.isBlank() || id.length() > 160 || actions == null || actions.size() > 4)
            throw new IllegalArgumentException("invalid_notification");
        List<String> actionIds = new ArrayList<>();
        for (Action action : actions) {
            if (action == null) throw new IllegalArgumentException("invalid_notification_action");
            requireOwnIntent(action.intent());
            actionIds.add(action.id());
        }
        if (deleteActionId != null && (!actionIds.contains(deleteActionId)
                || !("cancel".equals(deleteActionId) || "close".equals(deleteActionId))))
            throw new IllegalArgumentException("invalid_dismiss_action");
        if (open != null) requireOwnIntent(open);
        String wire = null;
        if (ongoing) wire = IslandPayloadV2.build(compact, title, body, actionIds, primaryActionId,
                alert, IslandPayloadV2.TIMEOUT_SECONDS, !alert);
        else IslandPayloadV2.validateActions(actionIds, primaryActionId);
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled()) return false;
            NotificationChannel channel = manager.getNotificationChannel(channelId);
            if (channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;

            String detail = IslandPayloadV2.bounded(body, 1000, "");
            int mark = context.getResources().getIdentifier("tryon_island_mark", "drawable", context.getPackageName());
            Notification.Builder builder = new Notification.Builder(context, channelId)
                    .setSmallIcon(mark == 0 ? android.R.drawable.ic_menu_camera : mark)
                    .setContentTitle(IslandPayloadV2.bounded(title, 80, "Try-on")).setContentText(detail)
                    .setStyle(new Notification.BigTextStyle().bigText(detail)).setOngoing(ongoing)
                    .setTimeoutAfter(IslandPayloadV2.TIMEOUT_SECONDS * 1000L)
                    .setOnlyAlertOnce(!alert).setVisibility(Notification.VISIBILITY_PRIVATE);
            if (open != null) builder.setContentIntent(open);
            Bundle actionBundle = new Bundle();
            for (Action action : actions) {
                Notification.Action nativeAction = new Notification.Action.Builder((Icon) null, action.label(), action.intent()).build();
                builder.addAction(nativeAction);
                if (action.id().equals(deleteActionId)) builder.setDeleteIntent(action.intent());
                actionBundle.putParcelable(action.id(), nativeAction);
            }
            if (ongoing) {
                Bundle extras = new Bundle();
                extras.putString(IslandPayloadV2.EXTRA, wire);
                extras.putBundle(IslandPayloadV2.ACTIONS, actionBundle);
                builder.addExtras(extras);
                // Android Live Updates remain a fallback on hosts without Taku's custom protocol.
                try { Notification.Builder.class.getMethod("setRequestPromotedOngoing", boolean.class).invoke(builder, true); }
                catch (ReflectiveOperationException | RuntimeException unsupported) { /* SDK 36 */ }
                try { Notification.Builder.class.getMethod("setShortCriticalText", String.class)
                        .invoke(builder, IslandPayloadV2.bounded(compact, 16, "Try-on")); }
                catch (ReflectiveOperationException | RuntimeException unsupported) { /* SDK 36 */ }
            }
            manager.notify(id, 1, builder.build());
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** SystemUI v2 excludes terminal failures. Keep the native notification and its Close / Retry intents. */
    public boolean postCard(String id, String title, String body, List<Action> actions,
            PendingIntent open, String service, String token, int heightDp) {
        if (service == null || !service.startsWith(context.getPackageName() + "/")
                || token == null || token.isBlank() || token.length() > 256 || heightDp < 96 || heightDp > 340)
            throw new IllegalArgumentException("invalid_island_content");
        return post(id, "Try-on stopped", title, body, false, actions, null, open, true);
    }

    private void requireOwnIntent(PendingIntent intent) {
        if (!context.getPackageName().equals(intent.getCreatorPackage())
                || intent.getCreatorUid() != context.getApplicationInfo().uid)
            throw new IllegalArgumentException("foreign_notification_action");
    }

    public void dismiss(String id) {
        if (id == null) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) manager.cancel(id, 1);
    }
}
