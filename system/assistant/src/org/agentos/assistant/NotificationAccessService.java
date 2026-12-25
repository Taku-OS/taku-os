package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/** Public SDK listener; exposes only irreversible opaque handles and update generations. */
public final class NotificationAccessService extends NotificationListenerService {
    record ActiveNotification(String handle, long generation, StatusBarNotification sbn, int channelLockscreenVisibility) {}

    private static final NotificationsLogic.HandleRegistry HANDLES = new NotificationsLogic.HandleRegistry();
    private static volatile NotificationAccessService connectedService;

    @Override public void onListenerConnected() {
        super.onListenerConnected();
        synchronized (NotificationAccessService.class) { connectedService = this; }
        StatusBarNotification[] current = getActiveNotifications();
        if (current != null) syncSnapshots(current);
    }
    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        super.onNotificationPosted(sbn);
        if (sbn != null) HANDLES.posted(sbn.getKey(), fingerprint(sbn), actionIntents(sbn));
    }
    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        super.onNotificationRemoved(sbn);
        if (sbn != null) HANDLES.removed(sbn.getKey());
    }
    @Override public void onListenerDisconnected() { disconnect(); super.onListenerDisconnected(); }
    @Override public void onDestroy() { disconnect(); super.onDestroy(); }
    private void disconnect() {
        synchronized (NotificationAccessService.class) {
            if (connectedService == this) {
                connectedService = null;
                HANDLES.clear();
            }
        }
    }
    static boolean granted(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) throw new IllegalStateException("NOTIFICATIONS_PROVIDER_ERROR");
        return manager.isNotificationListenerAccessGranted(new ComponentName(context, NotificationAccessService.class));
    }
    static boolean connected() { return connectedService != null; }
    static void rebind(Context context) {
        if (granted(context) && !connected()) requestRebind(new ComponentName(context, NotificationAccessService.class));
    }
    private static NotificationAccessService require(Context context) {
        if (!granted(context)) throw new IllegalStateException("NOTIFICATION_ACCESS_DISABLED");
        NotificationAccessService service = connectedService;
        if (service == null) {
            rebind(context);
            throw new IllegalStateException("NOTIFICATION_LISTENER_DISCONNECTED");
        }
        return service;
    }
    static List<ActiveNotification> active(Context context) {
        NotificationAccessService service = require(context);
        StatusBarNotification[] active = service.getActiveNotifications();
        if (active == null || connectedService != service) throw new IllegalStateException("NOTIFICATION_LISTENER_DISCONNECTED");
        RankingMap rankingMap;
        boolean rankingFailed = false;
        try { rankingMap = service.getCurrentRanking(); }
        catch (RuntimeException failClosed) { rankingMap = null; rankingFailed = true; }
        List<NotificationsLogic.HandleRegistry.Live> live = syncSnapshots(active);
        List<ActiveNotification> result = new ArrayList<>(active.length);
        for (int i = 0; i < active.length; i++) {
            NotificationsLogic.HandleRegistry.Live entry = live.get(i);
            int channelVisibility = rankingFailed
                    ? Notification.VISIBILITY_SECRET
                    : channelLockscreenVisibility(rankingMap, active[i].getKey());
            result.add(new ActiveNotification(entry.handle(), entry.generation(), active[i], channelVisibility));
        }
        return result;
    }

    private static int channelLockscreenVisibility(RankingMap rankingMap, String rawKey) {
        if (rankingMap == null || rawKey == null) return NotificationsLogic.VISIBILITY_NO_OVERRIDE;
        try {
            Ranking ranking = new Ranking();
            if (!rankingMap.getRanking(rawKey, ranking)) return NotificationsLogic.VISIBILITY_NO_OVERRIDE;
            NotificationChannel channel = ranking.getChannel();
            return channel == null ? NotificationsLogic.VISIBILITY_NO_OVERRIDE : channel.getLockscreenVisibility();
        } catch (RuntimeException failClosed) {
            return Notification.VISIBILITY_SECRET;
        }
    }
    static void dismiss(Context context, String rawKey) { require(context).cancelNotification(rawKey); }
    static RemoteInput replyTarget(Notification.Action action) {
        RemoteInput[] inputs = action.getRemoteInputs();
        if (inputs == null) return null;
        String[] keys = new String[inputs.length];
        boolean[] freeForm = new boolean[inputs.length];
        for (int i = 0; i < inputs.length; i++) {
            keys[i] = inputs[i].getResultKey();
            freeForm[i] = inputs[i].getAllowFreeFormInput();
        }
        int selected = NotificationsLogic.replyIndex(keys, freeForm);
        if (selected < 0) return null;
        RemoteInput[] data = action.getDataOnlyRemoteInputs();
        if (data != null) for (RemoteInput field : data)
            if (keys[selected].equals(field.getResultKey())) return null;
        return inputs[selected];
    }

    static void invoke(Context context, Notification.Action action, String reply) {
        require(context);
        if (action.actionIntent == null) throw new IllegalArgumentException("ACTION_NOT_INVOCABLE");
        try {
            if (reply == null) action.actionIntent.send();
            else {
                RemoteInput target = replyTarget(action);
                if (target == null) throw new IllegalArgumentException("ACTION_NOT_REPLYABLE");
                Bundle results = new Bundle();
                results.putCharSequence(target.getResultKey(), reply);
                Intent fillIn = new Intent();
                RemoteInput.addResultsToIntent(new RemoteInput[]{target}, fillIn, results);
                action.actionIntent.send(context, 0, fillIn);
            }
        } catch (PendingIntent.CanceledException canceled) { throw new IllegalStateException("ACTION_CANCELED"); }
    }

    private static List<NotificationsLogic.HandleRegistry.Live> syncSnapshots(StatusBarNotification[] active) {
        List<NotificationsLogic.HandleRegistry.ActiveSnapshot> snapshots = new ArrayList<>(active.length);
        for (StatusBarNotification sbn : active) {
            snapshots.add(new NotificationsLogic.HandleRegistry.ActiveSnapshot(
                    sbn.getKey(), fingerprint(sbn), actionIntents(sbn)));
        }
        return HANDLES.syncActive(snapshots);
    }

    /** Pin active action PendingIntents so PendingIntent.equals() detects swaps without unparcel identity churn. */
    private static List<PendingIntent> actionIntents(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null || n.actions == null || n.actions.length == 0) return List.of();
        List<PendingIntent> intents = new ArrayList<>(n.actions.length);
        for (Notification.Action action : n.actions) intents.add(action == null ? null : action.actionIntent);
        return intents;
    }

    /** Hash-only snapshot fingerprint for update detection; never stores notification text. */
    private static String fingerprint(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        Bundle extras = n == null || n.extras == null ? Bundle.EMPTY : n.extras;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            feed(md, sbn.getKey());
            feed(md, Long.toString(sbn.getPostTime()));
            feed(md, Integer.toString(sbn.getId()));
            feed(md, Boolean.toString(sbn.isClearable()));
            feed(md, Boolean.toString(sbn.isOngoing()));
            if (n != null) {
                feed(md, Long.toString(n.when));
                feed(md, Integer.toString(n.flags));
                feed(md, Integer.toString(n.visibility));
                feed(md, n.category);
                feed(md, n.getChannelId());
                feed(md, sbn.getTag());
                feed(md, sbn.getGroupKey());
                feed(md, text(n.tickerText));
                feed(md, text(extras.getCharSequence(Notification.EXTRA_TITLE)));
                feed(md, text(extras.getCharSequence(Notification.EXTRA_TEXT)));
                feed(md, text(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)));
                feed(md, text(extras.getCharSequence(Notification.EXTRA_SUB_TEXT)));
                feed(md, text(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)));
                feed(md, Boolean.toString(n.publicVersion != null));
                if (n.actions != null) {
                    feed(md, Integer.toString(n.actions.length));
                    for (Notification.Action action : n.actions) {
                        if (action == null) { feed(md, "null"); continue; }
                        feed(md, text(action.title));
                        feed(md, Boolean.toString(action.actionIntent != null));
                        if (action.actionIntent != null) {
                            feed(md, action.actionIntent.getCreatorPackage());
                            feed(md, Integer.toString(action.actionIntent.getCreatorUid()));
                        }
                        feed(md, Boolean.toString(action.getExtras().containsKey("org.agentos.taku.AGENT_PROMPT")));
                        RemoteInput[] inputs = action.getRemoteInputs();
                        feed(md, Integer.toString(inputs == null ? 0 : inputs.length));
                        if (inputs != null) for (RemoteInput input : inputs) {
                            feed(md, input.getResultKey());
                            feed(md, Boolean.toString(input.getAllowFreeFormInput()));
                            feed(md, text(input.getLabel()));
                        }
                    }
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void feed(MessageDigest md, String value) {
        if (value != null) md.update(value.getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
    }

    private static String text(CharSequence value) { return value == null ? "" : value.toString(); }
}
