package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

final class BackupBridge {
    record Approval(JSONObject arguments, JSONArray details) {}
    static boolean observation(JSONObject args) { return args != null && "status".equals(args.opt("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && "trigger_backup".equals(args.opt("action")); }
    static boolean requiresVoucher(JSONObject args) { return requiresApproval(args); }
    static String approvalReason(JSONObject args) { return "Start a backup using the currently selected backup transport?"; }
    private static JSONObject payload(JSONObject input, boolean frozen) throws Exception {
        boolean trigger = requiresApproval(input);
        JSONObject args = P3CapabilityBridge.payload(input, "backup", Set.of("status", "trigger_backup"),
                trigger ? frozen ? Set.of("scope", "activeTransport") : Set.of("scope") : Set.of());
        if (trigger) args.put("scope", P3CapabilityBridge.option(args, "scope", "all", Set.of("all", "settings"), "INVALID_SCOPE"));
        return args;
    }
    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = payload(input, false);
        if (!requiresApproval(input)) throw new IOException("BACKUP_ACTION_UNSUPPORTED");
        JSONObject resolved = P3CapabilityBridge.call("backup", "resolve_action", args);
        if (!args.getString("scope").equals(resolved.optString("scope")) || !(resolved.opt("activeTransport") instanceof String transport))
            throw new IOException("BACKUP_PROVIDER_ERROR");
        SensitiveActionConfirmation.backupTriggerDecision(args.getString("scope"), transport);
        args.put("action", "trigger_backup").put("activeTransport", transport);
        return new Approval(args, new JSONArray().put("Backup scope: " + args.getString("scope"))
                .put("Backup transport: " + transport)
                .put("This requests backup through the selected transport and may send device data off the phone. Completion is not guaranteed."));
    }
    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        JSONObject args = payload(input, true);
        if (requiresVoucher(input)) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty() || !(args.opt("activeTransport") instanceof String transport))
                throw new IOException("BACKUP_CONFIRMATION_REQUIRED");
            SensitiveActionConfirmation.backupTriggerDecision(args.getString("scope"), transport);
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        return P3CapabilityBridge.call("backup", input.getString("action"), args);
    }
    static JSONObject definition() throws Exception {
        return P3CapabilityBridge.definition("backup",
                "Read Android BackupManager and Seedvault state with action=status; available readOnly without approval, unknown booleans/timestamps are null, transport names only (no account destinations). trigger_backup accepts scope all (default: schedule current eligible pending pass) or settings (request android/@pm@ only). ALWAYS requires native approval, even full; blocked readOnly. Native preflight freezes scope and active transport; provider atomically consumes a single-use UI voucher then rechecks enabled/transport before requesting backup. Raw content call cannot bypass approval. BACKUP_DISABLED, BACKUP_TRANSPORT_UNAVAILABLE, BACKUP_STATE_CHANGED and BACKUP_TRIGGER_UNAVAILABLE fail honestly. requested=true/completed=false is scheduling, not a completed backup. No model confirmation fields, no separate confirm_action. See taku-open-access references/p3-utilities.md.",
                new JSONObject().put("action", P3CapabilityBridge.enumeration("status", "trigger_backup"))
                        .put("scope", P3CapabilityBridge.enumeration("all", "settings").put("default", "all")));
    }
    private BackupBridge() {}
}
