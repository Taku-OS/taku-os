package org.agentos.assistant;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.RemoteInput;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

/** Adapts live framework notifications to redacted records; never persists notification content. */
final class NotificationsStore {
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "status", Set.of(),
            "list", Set.of("packageName", "query", "includeOngoing", "includeGroupSummary", "clearableOnly", "limit", "offset"),
            "get", Set.of("key"),
            "dismiss", Set.of("key", "generation", "confirmation"),
            "act", Set.of("key", "generation", "actionIndex", "actionTitle", "confirmation"),
            "reply", Set.of("key", "generation", "actionIndex", "actionTitle", "text", "confirmation"),
            "resolve_action", Set.of("action", "key", "actionIndex", "text"));

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        if (method == null || !FIELDS.containsKey(method)) throw new IllegalArgumentException("NOTIFICATIONS_ACTION_UNSUPPORTED");
        for (var keys = input.keys(); keys.hasNext();)
            if (!FIELDS.get(method).contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
        if (method.equals("status")) return status(context);
        if (method.equals("list")) {
            String packageName = optionalString(input, "packageName", 256), query = optionalString(input, "query", 256);
            int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
            boolean ongoing = flag(input, "includeOngoing", true), summary = flag(input, "includeGroupSummary", false),
                    clearable = flag(input, "clearableOnly", false);
            List<NotificationsLogic.Item> rows = new ArrayList<>();
            for (NotificationAccessService.ActiveNotification active : NotificationAccessService.active(context)) {
                rows.add(record(context, active.handle(), active.generation(), active.sbn(), active.channelLockscreenVisibility()));
            }
            NotificationsLogic.Page page = NotificationsLogic.list(rows, packageName, query, ongoing, summary, clearable, limit, offset);
            JSONArray items = new JSONArray();
            for (NotificationsLogic.Item item : page.items()) items.put(json(item));
            return new JSONObject().put("items", items).put("total", page.total())
                    .put("nextOffset", page.nextOffset() == null ? JSONObject.NULL : page.nextOffset());
        }
        String operation = method.equals("resolve_action") ? optionalString(input, "action", 32) : method;
        if (!Set.of("get", "dismiss", "act", "reply").contains(operation) || method.equals("resolve_action") && operation.equals("get"))
            throw new IllegalArgumentException("NOTIFICATIONS_ACTION_UNSUPPORTED");
        if (operation.equals("dismiss") && (input.has("actionIndex") || input.has("actionTitle") || input.has("text"))
                || operation.equals("act") && input.has("text")) throw new IllegalArgumentException("INVALID_ARGUMENT");
        boolean executingWrite = !method.equals("resolve_action") && !operation.equals("get");
        // Fail closed before inspecting notifications or invoking PendingIntents.
        if (executingWrite) requireConfirmation(input);
        String key = requiredKey(input);
        int index = Set.of("act", "reply").contains(operation) ? actionIndex(input) : -1;
        String reply = operation.equals("reply") ? NotificationsLogic.replyText(input.opt("text")) : null;
        long expectedGeneration = executingWrite ? requiredGeneration(input) : -1;
        String expectedActionTitle = executingWrite && !operation.equals("dismiss") ? requiredActionTitle(input) : null;
        if (executingWrite) {
            String decision = switch (operation) {
                case "dismiss" -> SensitiveActionConfirmation.notificationDismissDecision(key, expectedGeneration);
                case "act" -> SensitiveActionConfirmation.notificationActDecision(key, expectedGeneration, index, expectedActionTitle);
                case "reply" -> SensitiveActionConfirmation.notificationReplyDecision(key, expectedGeneration, index, expectedActionTitle, reply);
                default -> throw new IllegalArgumentException("NOTIFICATIONS_ACTION_UNSUPPORTED");
            };
            consumeConfirmation(input, decision);
        }
        NotificationAccessService.ActiveNotification live = find(context, key);
        if (executingWrite && live.generation() != expectedGeneration) throw new IllegalStateException("NOTIFICATION_CHANGED");
        NotificationsLogic.Item item = record(context, live.handle(), live.generation(), live.sbn(), live.channelLockscreenVisibility());
        if (operation.equals("get")) return json(item);
        NotificationsLogic.Action action = NotificationsLogic.resolve(item, operation, index);
        if (method.equals("resolve_action")) return new JSONObject().put("key", item.key()).put("generation", item.generation())
                .put("packageName", item.packageName()).put("appName", item.appName()).put("title", item.title())
                .put("otpRedacted", item.otpRedacted()).put("clearable", item.clearable())
                .put("actionIndex", action == null ? JSONObject.NULL : action.index())
                .put("actionTitle", action == null ? "" : action.title()).put("hasReply", action != null && action.hasReply())
                .put("isAiAction", action != null && action.isAiAction());
        if (!operation.equals("dismiss") && !action.title().equals(expectedActionTitle)) {
            throw new IllegalStateException("NOTIFICATION_CHANGED");
        }
        if (operation.equals("dismiss")) {
            NotificationAccessService.dismiss(context, live.sbn().getKey());
            return new JSONObject().put("key", key).put("generation", expectedGeneration)
                    .put("dismissed", true).put("verified", awaitRemoval(context, key, expectedGeneration));
        }
        NotificationAccessService.invoke(context, live.sbn().getNotification().actions[index], reply);
        return new JSONObject().put("key", key).put("generation", expectedGeneration).put("actionIndex", index)
                .put("actionTitle", action.title()).put(operation.equals("reply") ? "replied" : "invoked", true);
    }

    static void requireConfirmation(JSONObject input) {
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null) throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        for (String field : new String[]{"key", "threadId", "turnId", "voucher"}) {
            if (!(confirmation.opt(field) instanceof String value) || value.isEmpty()) {
                throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
            }
        }
    }

    static void consumeConfirmation(JSONObject input, String decision) {
        requireConfirmation(input);
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (!UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"), decision, confirmation.optString("voucher"))) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
    }

    private static JSONObject status(Context context) throws Exception {
        boolean granted = NotificationAccessService.granted(context), connected = granted && NotificationAccessService.connected();
        Object count = JSONObject.NULL;
        if (connected) {
            try { count = NotificationAccessService.active(context).size(); }
            catch (IllegalStateException unavailable) {
                if (!Set.of("NOTIFICATION_ACCESS_DISABLED", "NOTIFICATION_LISTENER_DISCONNECTED").contains(unavailable.getMessage())) throw unavailable;
                granted = NotificationAccessService.granted(context); connected = false;
            }
        }
        if (granted && !connected) NotificationAccessService.rebind(context);
        return new JSONObject().put("listenerGranted", granted).put("listenerConnected", connected).put("activeCount", count);
    }

    private static NotificationAccessService.ActiveNotification find(Context context, String handle) {
        for (NotificationAccessService.ActiveNotification item : NotificationAccessService.active(context)) {
            if (handle.equals(item.handle())) return item;
        }
        throw new IllegalArgumentException("NOTIFICATION_NOT_FOUND");
    }

    private static boolean awaitRemoval(Context context, String handle, long generation) {
        long deadline = SystemClock.elapsedRealtime() + 1500;
        do {
            try {
                boolean found = false;
                for (NotificationAccessService.ActiveNotification item : NotificationAccessService.active(context)) {
                    if (handle.equals(item.handle()) && item.generation() == generation) { found = true; break; }
                }
                if (!found) return true;
            } catch (IllegalStateException unavailable) {
                if (!Set.of("NOTIFICATION_ACCESS_DISABLED", "NOTIFICATION_LISTENER_DISCONNECTED").contains(unavailable.getMessage())) throw unavailable;
                return false;
            }
            if (SystemClock.elapsedRealtime() >= deadline || Thread.currentThread().isInterrupted()) return false;
            SystemClock.sleep(50);
        } while (true);
    }

    private static boolean isDeviceLocked(Context context) {
        try {
            KeyguardManager manager = context.getSystemService(KeyguardManager.class);
            if (manager == null) return true; // Fail closed when lock state cannot be determined.
            return manager.isDeviceLocked() || manager.isKeyguardLocked();
        } catch (RuntimeException failClosed) {
            return true;
        }
    }

    private static boolean showOnLockScreen(Context context) {
        try {
            return Settings.Secure.getInt(context.getContentResolver(), "lock_screen_show_notifications", 1) != 0;
        } catch (RuntimeException failClosed) {
            return false;
        }
    }

    private static NotificationsLogic.Item record(
            Context context, String handle, long generation, StatusBarNotification source, int channelLockscreenVisibility) {
        Notification n = source.getNotification();
        String appName = source.getPackageName();
        try { appName = context.getPackageManager().getApplicationInfo(source.getPackageName(), 0)
                .loadLabel(context.getPackageManager()).toString(); }
        catch (PackageManager.NameNotFoundException uninstalled) { /* Keep the authoritative package name. */ }
        boolean locked = isDeviceLocked(context);
        int effectiveVisibility = NotificationsLogic.effectiveVisibility(n.visibility, channelLockscreenVisibility);
        NotificationsLogic.LockPolicy policy = NotificationsLogic.lockPolicy(
                locked, !locked || showOnLockScreen(context), effectiveVisibility, n.publicVersion != null);
        boolean metadataSensitive = NotificationsLogic.matchesSensitiveMetadata(
                source.getKey(), source.getTag(), n.getChannelId(), source.getGroupKey());
        boolean forceRedacted = metadataSensitive || n.visibility == Notification.VISIBILITY_SECRET
                || policy == NotificationsLogic.LockPolicy.LOCKED_REDACTED;
        if (forceRedacted) {
            return new NotificationsLogic.Item(handle, generation, source.getPackageName(), appName, source.getId(),
                    "", source.getPostTime(), "", "", "", source.isOngoing(), source.isClearable(),
                    (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0, "", "", "", "", "", "",
                    List.of(), true, List.of(), List.of());
        }
        boolean publicOnly = policy == NotificationsLogic.LockPolicy.LOCKED_PUBLIC_VERSION;
        Notification visible = publicOnly ? n.publicVersion : n;
        Bundle extras = visible.extras == null ? Bundle.EMPTY : visible.extras;
        List<NotificationsLogic.Message> messages = new ArrayList<>();
        for (String field : List.of(Notification.EXTRA_MESSAGES, Notification.EXTRA_HISTORIC_MESSAGES)) {
            Parcelable[] bundles = extras.getParcelableArray(field);
            if (bundles == null) continue;
            for (Notification.MessagingStyle.Message message : Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles)) {
                CharSequence sender = message.getSenderPerson() == null ? message.getSender() : message.getSenderPerson().getName();
                messages.add(new NotificationsLogic.Message(string(sender), string(message.getText()), message.getTimestamp()));
            }
        }
        List<NotificationsLogic.Action> actions = new ArrayList<>();
        List<String> extraText = new ArrayList<>();
        // Never expose or invoke private PendingIntents when projecting a lockscreen publicVersion.
        if (!publicOnly && visible.actions != null) for (int i = 0; i < visible.actions.length; i++) {
            Notification.Action action = visible.actions[i];
            if (action == null) continue;
            RemoteInput[] inputs = action.getRemoteInputs();
            RemoteInput[] dataInputs = action.getDataOnlyRemoteInputs();
            List<String> labels = new ArrayList<>();
            for (RemoteInput[] group : new RemoteInput[][]{inputs, dataInputs}) if (group != null)
                for (RemoteInput input : group) {
                    labels.add(string(input.getLabel()));
                    if (input.getChoices() != null) for (CharSequence choice : input.getChoices()) extraText.add(string(choice));
                }
            boolean textReplyable = NotificationAccessService.replyTarget(action) != null;
            actions.add(new NotificationsLogic.Action(i, string(action.title), inputs != null && inputs.length > 0 || dataInputs != null && dataInputs.length > 0,
                    String.join("\n", labels), action.getExtras().containsKey("org.agentos.taku.AGENT_PROMPT"), action.actionIntent != null, textReplyable));
        }
        // Also scan expanded/inbox content and reply history even when they are not serialized.
        for (String field : List.of(Notification.EXTRA_TITLE_BIG, Notification.EXTRA_SUMMARY_TEXT, Notification.EXTRA_INFO_TEXT,
                Notification.EXTRA_REMOTE_INPUT_DRAFT, Notification.EXTRA_SELF_DISPLAY_NAME, Notification.EXTRA_PICTURE_CONTENT_DESCRIPTION))
            extraText.add(string(extras.getCharSequence(field)));
        for (String field : List.of(Notification.EXTRA_TEXT_LINES, Notification.EXTRA_REMOTE_INPUT_HISTORY)) {
            CharSequence[] lines = extras.getCharSequenceArray(field);
            if (lines != null) for (CharSequence line : lines) extraText.add(string(line));
        }
        return new NotificationsLogic.Item(handle, generation, source.getPackageName(), appName, source.getId(),
                publicOnly ? "" : source.getTag(), source.getPostTime(),
                publicOnly ? "" : n.category, publicOnly ? "" : n.getChannelId(), publicOnly ? "" : source.getGroupKey(),
                source.isOngoing(), source.isClearable(), (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0,
                string(extras.getCharSequence(Notification.EXTRA_TITLE)),
                string(extras.getCharSequence(Notification.EXTRA_TEXT)),
                string(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)),
                string(extras.getCharSequence(Notification.EXTRA_SUB_TEXT)),
                string(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)),
                string(visible.tickerText), messages, false, actions, extraText);
    }

    static JSONObject json(NotificationsLogic.Item n) throws Exception {
        JSONArray messages = new JSONArray(), actions = new JSONArray();
        for (NotificationsLogic.Message message : n.messages()) messages.put(new JSONObject().put("sender", message.sender())
                .put("text", message.text()).put("timeMs", message.timeMs()));
        for (NotificationsLogic.Action action : n.actions()) actions.put(new JSONObject().put("index", action.index())
                .put("title", action.title()).put("hasReply", action.hasReply()).put("textReplyable", action.textReplyable()).put("replyLabel", action.replyLabel()).put("isAiAction", action.isAiAction()));
        JSONObject out = new JSONObject().put("key", n.key()).put("generation", n.generation())
                .put("packageName", n.packageName()).put("appName", n.appName()).put("id", n.id())
                .put("postTimeMs", n.postTimeMs()).put("ongoing", n.ongoing()).put("clearable", n.clearable())
                .put("groupSummary", n.groupSummary()).put("title", n.title())
                .put("text", n.bigText().isEmpty() ? n.text() : n.bigText())
                .put("subText", n.subText()).put("conversationTitle", n.conversationTitle())
                .put("messages", messages).put("otpRedacted", n.otpRedacted()).put("actions", actions);
        if (!n.otpRedacted()) {
            out.put("tag", n.tag()).put("category", n.category())
                    .put("channelId", n.channelId()).put("groupKey", n.groupKey());
        }
        return out;
    }

    private static String requiredKey(JSONObject input) {
        if (!(input.opt("key") instanceof String key) || key.isBlank() || key.length() > 128 || key.indexOf(0) >= 0)
            throw new IllegalArgumentException("INVALID_KEY");
        return key;
    }
    private static long requiredGeneration(JSONObject input) {
        long generation = NativeAppAccess.integer(input.opt("generation"), "INVALID_ARGUMENT");
        if (generation <= 0) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return generation;
    }
    private static String requiredActionTitle(JSONObject input) {
        if (!(input.opt("actionTitle") instanceof String title) || title.length() > 2000 || title.indexOf(0) >= 0)
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        return title;
    }
    private static int actionIndex(JSONObject input) {
        long value = NativeAppAccess.integer(input.opt("actionIndex"), "INVALID_ACTION_INDEX");
        if (value < 0 || value > Integer.MAX_VALUE) throw new IllegalArgumentException("INVALID_ACTION_INDEX");
        return (int) value;
    }
    private static String optionalString(JSONObject input, String field, int max) {
        if (!input.has(field)) return "";
        if (!(input.opt(field) instanceof String value) || value.length() > max || value.indexOf(0) >= 0)
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        return value;
    }
    private static boolean flag(JSONObject input, String key, boolean defaultValue) {
        return input.has(key) ? NativeAppAccess.flag(input, key) : defaultValue;
    }
    private static String string(CharSequence value) { return value == null ? "" : value.toString(); }
    private NotificationsStore() {}
}
