package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Call semantics independent of Android and its storage APIs. */
final class CallsLogic {
    static final Comparator<Call> NEWEST_FIRST = Comparator.comparingLong(Call::dateMs)
            .thenComparingLong(Call::callId).reversed();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    record Call(long callId, int type, String number, int presentation, String contactName,
                long dateMs, long durationSec, boolean isRead, boolean isNew) {
        Call {
            // Never infer identity from cached values on a presentation-restricted record.
            number = presentation == 1 && number != null ? number : "";
            contactName = presentation == 1 && contactName != null ? contactName.trim() : "";
        }
        boolean contactKnown() { return !contactName.isEmpty(); }
    }

    record Summary(Call latest, List<String> times, List<Long> callIds) {}
    record Page(List<Call> items, List<Summary> summary, Integer nextOffset) {}

    static int type(String value) {
        if (value == null) throw new IllegalArgumentException("INVALID_CALL_TYPE");
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "all" -> 0;
            case "incoming" -> 1;
            case "outgoing" -> 2;
            case "missed" -> 3;
            case "rejected" -> 5;
            case "blocked" -> 6;
            default -> throw new IllegalArgumentException("INVALID_CALL_TYPE");
        };
    }

    static String typeName(int type) {
        return switch (type) {
            case 1 -> "incoming";
            case 2 -> "outgoing";
            case 3 -> "missed";
            case 4 -> "voicemail";
            case 5 -> "rejected";
            case 6 -> "blocked";
            case 7 -> "answered_externally";
            default -> "unknown";
        };
    }

    static String presentation(int value) {
        return switch (value) {
            case 1 -> "allowed";
            case 2 -> "restricted";
            case 4 -> "payphone";
            default -> "unknown";
        };
    }

    static boolean matches(Call call, int type, long from, long to, String query, boolean unreadOnly) {
        String needle = query.toLowerCase(Locale.ROOT);
        return (type == 0 || call.type == type) && call.dateMs >= from && call.dateMs < to
                && (!unreadOnly || !call.isRead)
                && (call.contactName.toLowerCase(Locale.ROOT).contains(needle)
                    || call.number.toLowerCase(Locale.ROOT).contains(needle));
    }

    /** Input is the matching, sorted slice after offset, with at most one lookahead row. */
    static Page page(List<Call> rows, int limit, int offset, ZoneId zone) {
        List<Call> items = List.copyOf(rows.subList(0, Math.min(rows.size(), limit)));
        Integer next = rows.size() > limit && (long) offset + limit <= Integer.MAX_VALUE ? offset + limit : null;
        Map<String, List<Call>> groups = new LinkedHashMap<>();
        for (Call call : items) {
            if (call.type != 3) continue;
            String number = call.number.replaceAll("[\\s().-]", "");
            // Full identity, never a name or suffix. Anonymous calls cannot be attributed to one caller.
            String key = number.isEmpty() ? "row:" + call.callId : "number:" + number;
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(call);
        }
        List<Summary> summary = new ArrayList<>();
        for (List<Call> group : groups.values()) {
            summary.add(new Summary(group.get(0), group.stream()
                    .map(call -> TIME.format(Instant.ofEpochMilli(call.dateMs).atZone(zone))).toList(),
                    group.stream().map(Call::callId).toList()));
        }
        return new Page(items, List.copyOf(summary), next);
    }

    /** Formatting only: never turn arbitrary text, a URI or a service code into a phone number. */
    static String dialableNumber(String raw) {
        if (raw == null || raw.length() > 128 || raw.trim().startsWith("-") || !raw.matches("[+0-9\\s().-]+"))
            throw new IllegalArgumentException("INVALID_PHONE_NUMBER");
        String number = raw.replaceAll("[\\s().-]", "");
        if (!number.matches("\\+?[0-9]{1,32}")) throw new IllegalArgumentException("INVALID_PHONE_NUMBER");
        return number;
    }

    /** Conservative prefixes also block emergency routing with appended digits. */
    static boolean emergencyPrefix(String number) {
        String digits = number.startsWith("+") ? number.substring(1) : number;
        // A longer +country-code number is international, not a local emergency prefix (e.g. +1 202...).
        if (number.startsWith("+") && digits.length() > 3) return false;
        return java.util.stream.Stream.of("911", "112", "999", "110", "119", "120", "122", "000", "118")
                .anyMatch(digits::startsWith);
    }

    private CallsLogic() {}
}
