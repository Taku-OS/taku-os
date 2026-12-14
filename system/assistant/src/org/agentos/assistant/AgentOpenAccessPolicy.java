package org.agentos.assistant;

import java.util.Set;
import java.util.function.Predicate;

/** Scope selection happens before parsing or dispatch and before clearing Binder identity. */
public final class AgentOpenAccessPolicy {
    private static final Set<String> ROOT_METHODS = Set.of(
            "plugin/install", "plugin/uninstall", "config/value/write", "config/mcpServer/reload",
            // Gate the entire multiplexed endpoint, including future inner operations.
            "manageAssistant", "manageSystemAi", "setSystemAi", "bindSystemAi",
            "bindSystemAiModel", "reorderSystemAi", "restoreSystemAi", "deleteSystemAiGroup",
            "panels/continue", "matter/dispatch", "sessions/removals",
            "interrupt", "cancelQueued", "readTaskDetail",
            // Lists every conversation's screen, task title and apps; inspectUi needs one of its leases.
            "workspaces/list",
            // Reads another App's visible controls, as capture/ reads screen content.
            "workspaces/inspectUi");
    private static final Set<String> CONTROL_READS = Set.of(
            "requests/list", "requests/read", "accounts/read", "accounts/keys", "accounts/agyRead",
            "taku_account/status", "taku_account_status",
            "taku_relay/status", "taku_relay/regions", "taku_relay/quota", "taku_relay/machines", "taku_relay/client-keys",
            "composer/read", "composer/receipt", "composer/options/read",
            "skills/read", "skills/community/catalog", "skills/community/detail",
            "skills/community/check-update", "skills/credentials/status");

    private static final Set<String> TRUSTED_WORKSPACES = Set.of(
            "workspaces/list", "workspaces/inspectUi", "workspaces/configure", "workspaces/release");

    private AgentOpenAccessPolicy() {}

    public static String requiredScope(String method) {
        // Draft/option writes can alter a later GUI submission; protect those as well as submit.
        boolean sensitiveFamily = method.startsWith("requests/") || method.startsWith("accounts/")
                || method.startsWith("composer/") || method.startsWith("skills/")
                || method.startsWith("capture/") || method.startsWith("jev/")
                || method.startsWith("account/login/") || method.startsWith("dining/poll/")
                || method.startsWith("taku_account/") || method.startsWith("taku_account_") || method.startsWith("taku_relay/")
                // Trusted callers only (see denial); the root scope is what is left if that check is ever bypassed.
                || method.startsWith("connectors/")
                || method.startsWith("shortcuts/") || method.startsWith("recordings/")
                // Trusted callers only, as are answers to requests and composer writes (see denial).
                || method.startsWith("events/");
        return ROOT_METHODS.contains(method) || sensitiveFamily && !CONTROL_READS.contains(method)
                ? "taku.root" : "taku.control";
    }

    public static String denial(String method, Predicate<String> allowed) {
        return denial(method, false, allowed);
    }

    public static String denial(String method, boolean trusted, Predicate<String> allowed) {
        // Workspace leases and shared conversation stores have no third-party UID ownership.
        if (TRUSTED_WORKSPACES.contains(method)) return trusted ? null : "WORKSPACE_PERMISSION_DENIED";
        if (method.startsWith("panels/") || method.startsWith("card-view/") ||
                method.startsWith("matter/") || method.equals("reply/read")) {
            return trusted ? null : "PERMISSION_DENIED";
        }
        // Connectors reach the phone owner's accounts in other services: their mail, files and
        // calendar, and which accounts are connected. No app's grant extends to them.
        if (method.startsWith("connectors/")) return trusted ? null : "PERMISSION_DENIED";
        // Answering a card is the user's answer (a confirmation, an approval or a choice), and a composer
        // write is the user's message or a conversation's options, its permission mode among them. No
        // conversation belongs to a third-party UID, so no grant answers or writes for the user.
        if ((method.startsWith("requests/") || method.startsWith("composer/")) && !CONTROL_READS.contains(method))
            return trusted ? null : "PERMISSION_DENIED";
        // The event bus acts as the user: confirming a proposal starts its turn, a binding lets an event
        // start one, buffers and proposals hold outside content, and publish speaks as the system producer.
        if (method.startsWith("events/")) return trusted ? null : "PERMISSION_DENIED";
        return allowed.test(requiredScope(method)) ? null : "PERMISSION_DENIED";
    }
}
