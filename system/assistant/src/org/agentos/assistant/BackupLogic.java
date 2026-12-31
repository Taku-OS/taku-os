package org.agentos.assistant;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Backup inputs and privacy-preserving transport names; never parse dumpsys destinations. */
final class BackupLogic {
    static final Set<String> ERRORS = Set.of("INVALID_ARGUMENT", "INVALID_SCOPE", "BACKUP_ACTION_UNSUPPORTED", "BACKUP_PERMISSION_DENIED",
            "BACKUP_PROVIDER_ERROR", "INVALID_JSON", "REQUEST_TOO_LARGE", "BACKUP_CONFIRMATION_REQUIRED", "BACKUP_DISABLED",
            "BACKUP_TRANSPORT_UNAVAILABLE", "BACKUP_STATE_CHANGED", "BACKUP_TRIGGER_UNAVAILABLE");
    static final String LAST_BACKUP_REASON = "Android BackupManager / Seedvault does not expose the last backup timestamp via public API.";
    static void validate(String method, Map<String, ?> input) {
        Set<String> allowed = switch (method == null ? "" : method) {
            case "status" -> Set.of();
            case "resolve_action" -> Set.of("scope");
            case "trigger_backup" -> Set.of("scope", "activeTransport", "confirmation");
            default -> throw new IllegalArgumentException("BACKUP_ACTION_UNSUPPORTED");
        };
        if (!allowed.containsAll(input.keySet())) throw new IllegalArgumentException("INVALID_ARGUMENT");
        if (input.containsKey("scope") && (!(input.get("scope") instanceof String s) || !Set.of("all", "settings").contains(s)))
            throw new IllegalArgumentException("INVALID_SCOPE");
    }
    // Accept only Java component/class identifiers, never user-facing transport labels or account names.
    static String transport(String value) {
        if (value == null || value.length() > 512) return null;
        String pkg = "[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+";
        return value.matches(pkg + "(?:/(?:\\.?[A-Za-z_][A-Za-z0-9_]*)(?:\\.[A-Za-z_][A-Za-z0-9_]*)*)?") ? value : null;
    }
    static List<String> transports(List<String> values) {
        LinkedHashSet<String> safe = new LinkedHashSet<>();
        if (values != null) for (String value : values) { String t = transport(value); if (t != null) safe.add(t); }
        return List.copyOf(safe);
    }
    static void ready(Boolean enabled, String transport) {
        if (!Boolean.TRUE.equals(enabled)) throw new IllegalStateException("BACKUP_DISABLED");
        if (transport(transport) == null) throw new IllegalStateException("BACKUP_TRANSPORT_UNAVAILABLE");
    }
    private BackupLogic() {}
}
