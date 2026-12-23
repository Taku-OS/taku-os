package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.agentos.lab.OneTimeCodeFilter;
import org.agentos.lab.SmsConfirmation;

/** SMS semantics with no Android/JSON dependency. OTP text is discarded at the record boundary. */
final class SmsLogic {
    static final Comparator<Message> NEWEST_FIRST = Comparator.comparingLong(Message::dateMs)
            .thenComparingLong(Message::messageId).reversed();

    record Message(long messageId, long threadId, int type, String address, String contactName,
                   long dateMs, boolean isRead, String body, boolean otpRedacted) {
        Message {
            address = address == null ? "" : address;
            contactName = contactName == null ? "" : contactName.trim();
            otpRedacted = otpRedacted || OneTimeCodeFilter.matches(body);
            body = otpRedacted || body == null ? "" : body;
        }
        boolean contactKnown() { return !contactName.isEmpty(); }
    }

    record Thread(Message latest, int messageCount, int unreadCount, List<Message> messages) {
        String latestSnippet() {
            String body = latest.body();
            int end = Math.min(body.length(), 160);
            if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
            return body.substring(0, end);
        }
    }
    record Page<T>(List<T> items, int total, Integer nextOffset) {}

    static int type(String value) {
        if (value == null) throw new IllegalArgumentException("INVALID_SMS_TYPE");
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "all" -> 0;
            case "inbox" -> 1;
            case "sent" -> 2;
            case "draft" -> 3;
            case "outbox" -> 4;
            case "failed" -> 5;
            case "queued" -> 6;
            default -> throw new IllegalArgumentException("INVALID_SMS_TYPE");
        };
    }

    static String typeName(int value) {
        return switch (value) {
            case 0 -> "all";
            case 1 -> "inbox";
            case 2 -> "sent";
            case 3 -> "draft";
            case 4 -> "outbox";
            case 5 -> "failed";
            case 6 -> "queued";
            default -> "unknown";
        };
    }

    static boolean matches(Message message, Long threadId, int type, Long from, Long to, String query, boolean unreadOnly) {
        return (threadId == null || message.threadId() == threadId) && (type == 0 || message.type() == type)
                && (from == null || message.dateMs() >= from) && (to == null || message.dateMs() < to)
                && (!unreadOnly || !message.isRead()) && matchesQuery(message, query);
    }

    static boolean matchesQuery(Message message, String query) {
        String needle = query.toLowerCase(Locale.ROOT);
        return needle.isEmpty() || message.contactName().toLowerCase(Locale.ROOT).contains(needle)
                || message.address().toLowerCase(Locale.ROOT).contains(needle)
                || !message.otpRedacted() && message.body().toLowerCase(Locale.ROOT).contains(needle);
    }

    static List<Thread> threads(List<Message> rows, String query, boolean unreadOnly) {
        Map<Long, List<Message>> groups = new LinkedHashMap<>();
        for (Message row : rows) groups.computeIfAbsent(row.threadId(), ignored -> new ArrayList<>()).add(row);
        List<Thread> threads = new ArrayList<>();
        for (List<Message> group : groups.values()) {
            group.sort(NEWEST_FIRST);
            int unread = (int) group.stream().filter(message -> !message.isRead()).count();
            if (unreadOnly && unread == 0 || group.stream().noneMatch(message -> matchesQuery(message, query))) continue;
            threads.add(new Thread(group.get(0), group.size(), unread, List.copyOf(group)));
        }
        threads.sort(Comparator.comparingLong((Thread thread) -> thread.latest().dateMs())
                .thenComparingLong(thread -> thread.latest().threadId()).reversed());
        return List.copyOf(threads);
    }

    static <T> Page<T> page(List<T> rows, int limit, int offset) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("INVALID_LIMIT");
        if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
        int start = Math.min(offset, rows.size()), end = (int) Math.min(rows.size(), (long) start + limit);
        return new Page<>(List.copyOf(rows.subList(start, end)), rows.size(), end < rows.size() ? end : null);
    }

    static String body(Object value) { return SmsConfirmation.body(value); }
    private SmsLogic() {}
}
