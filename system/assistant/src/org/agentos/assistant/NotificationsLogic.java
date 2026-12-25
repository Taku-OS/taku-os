package org.agentos.assistant;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.agentos.lab.OneTimeCodeFilter;
import org.agentos.lab.SmsConfirmation;

/** Active-notification semantics. Sensitive content and metadata never survive the record boundary. */
final class NotificationsLogic {
    static final int VISIBILITY_NO_OVERRIDE = -1000;
    static final Set<String> ERRORS = Set.of("NOTIFICATIONS_PERMISSION_DENIED", "NOTIFICATIONS_PROVIDER_ERROR",
            "NOTIFICATIONS_ACTION_UNSUPPORTED", "NOTIFICATIONS_CONFIRMATION_REQUIRED", "NOTIFICATION_ACCESS_DISABLED",
            "NOTIFICATION_LISTENER_DISCONNECTED", "NOTIFICATION_NOT_FOUND", "NOTIFICATION_CHANGED",
            "NOTIFICATION_NOT_CLEARABLE", "NOTIFICATION_OTP_REDACTED", "INVALID_ACTION_INDEX", "ACTION_IS_AI_ACTION",
            "ACTION_REQUIRES_REPLY", "ACTION_NOT_INVOCABLE", "ACTION_NOT_REPLYABLE", "ACTION_CANCELED",
            "INVALID_REPLY_TEXT", "INVALID_KEY", "INVALID_ARGUMENT", "INVALID_LIMIT", "INVALID_OFFSET",
            "INVALID_JSON", "REQUEST_TOO_LARGE", "RESULT_TOO_LARGE_NARROW_QUERY");

    enum LockPolicy { UNLOCKED, LOCKED_PUBLIC, LOCKED_PUBLIC_VERSION, LOCKED_REDACTED }

    /** Combine notification visibility with any user-configured channel lockscreen override (fail-closed, most restrictive wins). */
    static int effectiveVisibility(int notificationVisibility, int channelLockscreenVisibility) {
        if (notificationVisibility < -1 || notificationVisibility > 1) return -1;
        if (channelLockscreenVisibility == VISIBILITY_NO_OVERRIDE) return notificationVisibility;
        if (channelLockscreenVisibility < -1 || channelLockscreenVisibility > 1) return -1;
        return Math.min(notificationVisibility, channelLockscreenVisibility);
    }

    /** Fail-closed lockscreen visibility classification matching Android Notification.VISIBILITY_* constants. */
    static LockPolicy lockPolicy(boolean deviceLocked, boolean showOnLockScreen, int visibility, boolean hasPublicVersion) {
        if (!deviceLocked) return LockPolicy.UNLOCKED;
        if (!showOnLockScreen) return LockPolicy.LOCKED_REDACTED;
        if (visibility == 1) return LockPolicy.LOCKED_PUBLIC;
        if (visibility == 0) return hasPublicVersion ? LockPolicy.LOCKED_PUBLIC_VERSION : LockPolicy.LOCKED_REDACTED;
        return LockPolicy.LOCKED_REDACTED;
    }

    /** Check raw framework key and app metadata for OTPs before constructing an Item. */
    static boolean matchesSensitiveMetadata(String... values) {
        List<String> parts = new ArrayList<>();
        if (values != null) {
            for (String value : values) {
                String cleaned = clean(value);
                if (cleaned.isEmpty()) continue;
                if (OneTimeCodeFilter.matches(cleaned)) return true;
                parts.add(cleaned);
            }
        }
        return !parts.isEmpty() && OneTimeCodeFilter.matches(String.join(" ", parts));
    }

    /** Irreversible random opaque handles + monotonically increasing per-update generations. */
    static final class HandleRegistry {
        record ActiveSnapshot(String rawKey, String fingerprint, List<?> actionTokens) {
            ActiveSnapshot(String rawKey, String fingerprint) { this(rawKey, fingerprint, List.of()); }
        }
        record Live(String handle, String rawKey, long generation) {}
        private static final class Entry {
            final String handle, rawKey;
            long generation;
            String fingerprint;
            List<?> actionTokens;
            Entry(String handle, String rawKey, long generation, String fingerprint, List<?> actionTokens) {
                this.handle = handle; this.rawKey = rawKey;
                this.generation = generation; this.fingerprint = fingerprint;
                this.actionTokens = actionTokens;
            }
        }
        private final SecureRandom rng = new SecureRandom();
        private final Map<String, Entry> byRawKey = new HashMap<>();
        private final Map<String, Entry> byHandle = new HashMap<>();
        private long nextGeneration = 1;

        synchronized Live posted(String rawKey, String fingerprint) {
            return posted(rawKey, fingerprint, List.of());
        }

        synchronized Live posted(String rawKey, String fingerprint, List<?> actionTokens) {
            String key = clean(rawKey), fp = clean(fingerprint);
            List<?> tokens = copyTokens(actionTokens);
            Entry existing = byRawKey.get(key);
            if (existing != null) {
                existing.generation = nextGeneration++;
                existing.fingerprint = fp;
                existing.actionTokens = tokens;
                return new Live(existing.handle, existing.rawKey, existing.generation);
            }
            Entry created = new Entry(newHandle(), key, nextGeneration++, fp, tokens);
            byRawKey.put(key, created);
            byHandle.put(created.handle, created);
            return new Live(created.handle, created.rawKey, created.generation);
        }

        synchronized void removed(String rawKey) {
            Entry existing = byRawKey.remove(clean(rawKey));
            if (existing != null) byHandle.remove(existing.handle);
        }

        synchronized void clear() {
            byRawKey.clear();
            byHandle.clear();
        }

        synchronized List<Live> syncActive(List<ActiveSnapshot> active) {
            Set<String> present = new HashSet<>();
            for (ActiveSnapshot snapshot : active) present.add(clean(snapshot.rawKey()));
            byRawKey.entrySet().removeIf(entry -> {
                if (present.contains(entry.getKey())) return false;
                byHandle.remove(entry.getValue().handle);
                return true;
            });
            List<Live> result = new ArrayList<>(active.size());
            for (ActiveSnapshot snapshot : active) {
                String key = clean(snapshot.rawKey()), fp = clean(snapshot.fingerprint());
                List<?> tokens = copyTokens(snapshot.actionTokens());
                Entry entry = byRawKey.get(key);
                if (entry == null) {
                    entry = new Entry(newHandle(), key, nextGeneration++, fp, tokens);
                    byRawKey.put(key, entry);
                    byHandle.put(entry.handle, entry);
                } else if (!entry.fingerprint.equals(fp) || !Objects.equals(entry.actionTokens, tokens)) {
                    entry.generation = nextGeneration++;
                    entry.fingerprint = fp;
                    entry.actionTokens = tokens;
                }
                result.add(new Live(entry.handle, entry.rawKey, entry.generation));
            }
            return result;
        }

        private static List<?> copyTokens(List<?> tokens) {
            return tokens == null || tokens.isEmpty() ? List.of() : Collections.unmodifiableList(new ArrayList<>(tokens));
        }

        synchronized Live lookupByHandle(String handle) {
            Entry entry = byHandle.get(clean(handle));
            return entry == null ? null : new Live(entry.handle, entry.rawKey, entry.generation);
        }

        private String newHandle() {
            byte[] raw = new byte[16];
            String handle;
            do {
                rng.nextBytes(raw);
                StringBuilder sb = new StringBuilder(34).append("n_");
                for (byte b : raw) {
                    sb.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
                }
                handle = sb.toString();
            } while (byHandle.containsKey(handle));
            return handle;
        }
    }

    record Message(String sender, String text, long timeMs) {
        Message { sender = clean(sender); text = clean(text); }
    }
    record Action(int index, String title, boolean hasReply, String replyLabel, boolean isAiAction,
                  boolean invocable, boolean textReplyable) {
        Action { title = clean(title); replyLabel = clean(replyLabel); }
    }
    record Item(String key, long generation, String packageName, String appName, int id, String tag, long postTimeMs,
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
            List<String> content = new ArrayList<>(List.of(title, text, bigText, subText, conversationTitle, tickerText,
                    tag, channelId, groupKey));
            for (Message message : messages) { content.add(message.sender()); content.add(message.text()); }
            for (Action action : actions) { content.add(action.title()); content.add(action.replyLabel()); }
            content.addAll(extraText);
            // Check each field (including app-controlled metadata) and the combined text.
            otpRedacted |= content.stream().anyMatch(OneTimeCodeFilter::matches)
                    || OneTimeCodeFilter.matches(String.join(" ", content));
            if (otpRedacted) {
                tag = ""; category = ""; channelId = ""; groupKey = "";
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
            if (item.groupSummary() || !item.clearable()) throw new IllegalArgumentException("NOTIFICATION_NOT_CLEARABLE");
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

    // Choice-only fields are not text targets. Two fields sharing a result key are ambiguous.
    static int replyIndex(String[] keys, boolean[] freeForm) {
        int selected = -1;
        for (int i = 0; i < keys.length; i++) {
            if (!freeForm[i]) continue;
            if (selected >= 0 || keys[i] == null || keys[i].isBlank()) return -1;
            selected = i;
        }
        if (selected >= 0) for (int i = 0; i < keys.length; i++)
            if (i != selected && keys[selected].equals(keys[i])) return -1;
        return selected;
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
