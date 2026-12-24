package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.agentos.lab.OneTimeCodeFilter;
import org.agentos.lab.SmsConfirmation;

/** Active-notification semantics. Sensitive content never survives the record boundary. */
final class NotificationsLogic {
    static final Set<String> ERRORS = Set.of("NOTIFICATIONS_PERMISSION_DENIED", "NOTIFICATIONS_PROVIDER_ERROR",
            "NOTIFICATIONS_ACTION_UNSUPPORTED", "NOTIFICATION_ACCESS_DISABLED", "NOTIFICATION_LISTENER_DISCONNECTED",
            "NOTIFICATION_NOT_FOUND", "NOTIFICATION_NOT_CLEARABLE", "NOTIFICATION_OTP_REDACTED",
            "INVALID_ACTION_INDEX", "ACTION_IS_AI_ACTION", "ACTION_REQUIRES_REPLY", "ACTION_NOT_INVOCABLE",
            "ACTION_NOT_REPLYABLE", "ACTION_CANCELED", "INVALID_REPLY_TEXT", "INVALID_KEY", "INVALID_ARGUMENT",
            "INVALID_LIMIT", "INVALID_OFFSET", "INVALID_JSON", "REQUEST_TOO_LARGE", "RESULT_TOO_LARGE_NARROW_QUERY");
    record Message(String sender, String text, long timeMs) {
        Message { sender = clean(sender); text = clean(text); }
    }
    record Action(int index, String title, boolean hasReply, String replyLabel, boolean isAiAction,
                  boolean invocable, boolean textReplyable) {
        Action { title = clean(title); replyLabel = clean(replyLabel); }
    }
    record Item(String key, String packageName, String appName, int id, String tag, long postTimeMs,
                String category, String channelId, String groupKey, boolean ongoing, boolean clearable,
                boolean groupSummary, String title, String text, String bigText, String subText,
                String conversationTitle, String tickerText, List<Message> messages, boolean otpRedacted,
                List<Action> actions, List<String> extraText) {
        Item {
            key = clean(key); packageName = clean(packageName); appName = clean(appName);
            tag = clean(tag); category = clean(category); channelId = clean(channelId); groupKey = clean(groupKey);
            title = clean(title); text = clean(text); bigText = clean(bigText); subText = clean(subText);
            conversationTitle = clean(conversationTitle); tickerText = clean(tickerText);
            messages = messages == null ? List.of() : List.copyOf(messages);
            actions = actions == null ? List.of() : List.copyOf(actions);
            extraText = extraText == null ? List.of() : List.copyOf(extraText);
            List<String> content = new ArrayList<>(List.of(title, text, bigText, subText, conversationTitle, tickerText));
            for (Message message : messages) { content.add(message.sender()); content.add(message.text()); }
            for (Action action : actions) { content.add(action.title()); content.add(action.replyLabel()); }
            content.addAll(extraText);
            // Check each field and the combined text: a code word and token can occupy different fields.
            otpRedacted |= content.stream().anyMatch(OneTimeCodeFilter::matches)
                    || OneTimeCodeFilter.matches(String.join(" ", content));
            if (otpRedacted) {
                title = ""; text = ""; bigText = ""; subText = ""; conversationTitle = ""; tickerText = "";
                messages = List.of(); actions = List.of(); extraText = List.of();
            }
        }
    }
    record Page(List<Item> items, int total, Integer nextOffset) {}

    static Page list(List<Item> rows, String packageName, String query, boolean includeOngoing,
                     boolean includeGroupSummary, boolean clearableOnly, int limit, int offset) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("INVALID_LIMIT");
        if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
        List<Item> selected = rows.stream().filter(n -> (packageName.isEmpty() || n.packageName().equals(packageName))
                && (includeOngoing || !n.ongoing()) && (includeGroupSummary || !n.groupSummary())
                && (!clearableOnly || n.clearable()) && matchesQuery(n, query))
                .sorted(Comparator.comparingLong(Item::postTimeMs).reversed().thenComparing(Item::key)).toList();
        int start = Math.min(offset, selected.size()), end = (int) Math.min(selected.size(), (long) start + limit);
        return new Page(List.copyOf(selected.subList(start, end)), selected.size(), end < selected.size() ? end : null);
    }

    static boolean matchesQuery(Item item, String query) {
        String needle = clean(query).toLowerCase(Locale.ROOT);
        if (needle.isEmpty() || contains(item.packageName(), needle) || contains(item.appName(), needle)) return true;
        // Never search keys, tags, group metadata, discarded text or actions for a redacted notification.
        if (item.otpRedacted()) return false;
        return List.of(item.title(), item.text(), item.bigText(), item.subText(), item.conversationTitle(), item.tickerText())
                .stream().anyMatch(s -> contains(s, needle))
                || item.messages().stream().anyMatch(m -> contains(m.sender(), needle) || contains(m.text(), needle))
                || item.actions().stream().anyMatch(a -> contains(a.title(), needle) || contains(a.replyLabel(), needle))
                || item.extraText().stream().anyMatch(s -> contains(s, needle));
    }

    /** Shared preconditions for approval resolution and the actual operation. */
    static Action resolve(Item item, String operation, int actionIndex) {
        if (!Set.of("dismiss", "act", "reply").contains(operation)) throw new IllegalArgumentException("NOTIFICATIONS_ACTION_UNSUPPORTED");
        if (item == null) throw new IllegalArgumentException("NOTIFICATION_NOT_FOUND");
        if (operation.equals("dismiss")) {
            if (!item.clearable()) throw new IllegalArgumentException("NOTIFICATION_NOT_CLEARABLE");
            return null;
        }
        if (item.otpRedacted()) throw new IllegalArgumentException("NOTIFICATION_OTP_REDACTED");
        Action action = item.actions().stream().filter(a -> a.index() == actionIndex).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("INVALID_ACTION_INDEX"));
        if (action.isAiAction()) throw new IllegalArgumentException("ACTION_IS_AI_ACTION");
        if (operation.equals("act") && action.hasReply()) throw new IllegalArgumentException("ACTION_REQUIRES_REPLY");
        if (operation.equals("reply") && (!action.hasReply() || !action.textReplyable())) throw new IllegalArgumentException("ACTION_NOT_REPLYABLE");
        if (!action.invocable()) throw new IllegalArgumentException("ACTION_NOT_INVOCABLE");
        return action;
    }

    static String replyText(Object value) {
        try { SmsConfirmation.body(value); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("INVALID_REPLY_TEXT"); }
        String text = (String) value;
        if (text.codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT))
            throw new IllegalArgumentException("INVALID_REPLY_TEXT");
        return text; // Preserve the full approved text, including intentional whitespace.
    }
    private static String clean(String value) { return value == null ? "" : value; }
    private static boolean contains(String value, String needle) { return value.toLowerCase(Locale.ROOT).contains(needle); }
    private NotificationsLogic() {}
}
