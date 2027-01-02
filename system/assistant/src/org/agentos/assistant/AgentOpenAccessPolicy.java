package org.agentos.assistant;

import java.util.Set;
import java.util.function.Predicate;

/** Scope selection happens before dispatch and before clearing Binder identity. */
public final class AgentOpenAccessPolicy {
    private static final Set<String> ROOT_METHODS = Set.of(
            "plugin/install", "plugin/uninstall", "config/value/write", "config/mcpServer/reload",
            // Gate the entire multiplexed endpoint, including future inner operations.
            "manageAssistant", "manageSystemAi", "setSystemAi", "bindSystemAi",
            "bindSystemAiModel", "reorderSystemAi", "restoreSystemAi", "deleteSystemAiGroup",
            "panels/continue", "matter/dispatch", "sessions/removals",
            // Lists every conversation's screen, task title and apps; inspectUi needs one of its leases.
            "workspaces/list",
            // Reads another App's visible controls, as capture/ reads screen content.
            "workspaces/inspectUi");
    private static final Set<String> CONTROL_READS = Set.of(
            "song/capabilities", "requests/list", "requests/read", "accounts/read", "accounts/keys", "accounts/agyRead",
            "taku_account/status", "taku_account_status",
            "taku_relay/status", "taku_relay/regions", "taku_relay/quota", "taku_relay/machines", "taku_relay/client-keys",
            "composer/read", "composer/receipt", "composer/options/read",
            "skills/read", "skills/community/catalog", "skills/community/detail",
            "skills/community/check-update", "skills/credentials/status",
            "runtime/list", "runtime/read", "runtime/account/read",
            "genui/capabilities");

    /**
     * Methods that hand out or replace a credential, or spend the owner's data or account: trusted
     * callers only (root, system, shell, platform-signed), whatever the Permission Center grants,
     * including taku.root. A ChatGPT sign-in hands out its device code, a Jev key replaces the
     * user's own, a Taku sign-in or sign-out changes whose Credits the device spends, and a runtime
     * download spends the owner's mobile data and storage.
     */
    public static final Set<String> CREDENTIAL_METHODS = Set.of("account/login/start", "jev/connect",
            "taku_account/login_password", "taku_account_login_password",
            "taku_account/login_email_code", "taku_account_login_email_code",
            "taku_account/login_oauth_start", "taku_account_login_oauth_start",
            "taku_account/logout", "taku_account_logout",
            "runtime/configure", "runtime/select", "runtime/remove",
            "runtime/install", "runtime/install/cancel", "runtime/cancelDownload", "runtime/uninstall",
            "runtime/update/check", "runtime/update", "runtime/update/auto",
            "runtime/account/save", "runtime/account/clear", "runtime/account/login", "runtime/account/cancel", "runtime/account/auth");

    // The platform Shortcuts UI has no blanket taku.root grant. callShortcut additionally
    // checks the caller package, platform signature and unlocked owner before dispatch.
    private static final Set<String> SIDEKICK_UI = Set.of(
            // The Shortcuts home screen loads these four lists alongside the Sidekick switch.
            "shortcuts/list", "shortcuts/runs", "shortcuts/triggers/list", "recordings/drafts",
            "shortcuts/sidekick/status", "shortcuts/sidekick/setEnabled", "shortcuts/sidekick/respond",
            "shortcuts/sidekick/run", "shortcuts/sidekick/quickAction",
            "shortcuts/sidekick/operation", "shortcuts/sidekick/cancel",
            "shortcuts/sidekick/config/get", "shortcuts/sidekick/config/set",
            "shortcuts/sidekick/show", "shortcuts/sidekick/dismiss", "shortcuts/sidekick/capture");

    private static final Set<String> TRUSTED_TASKS = Set.of("interrupt", "cancelQueued", "readTaskDetail",
            "nativeFigurineDelivery", "nativeFigurineReady", "figurine/read", "figurine/view", "figurine/island");
    // A frame shows everything inspectUi reads and more, including fields the Vault masks.
    private static final Set<String> TRUSTED_WORKSPACES = Set.of(
            "workspaces/list", "workspaces/livePolicy", "workspaces/inspectUi", "workspaces/frame", "workspaces/configure", "workspaces/release");

    private static final Set<String> SHARED_SESSIONS = Set.of(
            "threads/list", "thread/pinToTop/set", "thread/markRead", "sessions/removals");

    private AgentOpenAccessPolicy() {}

    /**
     * The conversation list, with what was last said in each, and what is pinned, read, archived, restored or
     * deleted in it belong to the phone's owner and have no record of which app may see which conversation. The
     * same operation is open to the same callers as a method of its own and through manageAssistant.
     */
    public static boolean isSharedSession(String operation) {
        return SHARED_SESSIONS.contains(operation);
    }

    /**
     * Cards, their source, what they were given and what they did belong to the phone's owner and are shared by
     * every trusted caller, without a record of which app made them. A method that is added here is one of them.
     */
    public static boolean isSharedGenUi(String method) {
        return method.startsWith("genui/") && !method.equals("genui/capabilities");
    }

    public static String requiredScope(String method) {
        // Draft/option writes can alter a later GUI submission; protect those as well as submit.
        boolean sensitiveFamily = method.startsWith("requests/") || method.startsWith("accounts/")
                || method.startsWith("composer/") || method.startsWith("skills/")
                || method.startsWith("song/") || method.startsWith("capture/") || method.startsWith("jev/")
                || method.startsWith("account/login/") || method.startsWith("dining/poll/")
                || method.startsWith("taku_account/") || method.startsWith("taku_account_") || method.startsWith("taku_relay/")
                // Trusted callers only (see denial); the root scope is what is left if that check is ever bypassed.
                || method.startsWith("connectors/")
                || method.startsWith("taku_service/") || method.equals("nativeContentWellbeing")
                || method.startsWith("shortcuts/") || method.startsWith("recordings/")
                // Event bindings can let an event start an agent turn, and buffers hold outside content.
                || method.startsWith("decisions/") || method.startsWith("events/")
                || method.startsWith("runtime/") || method.startsWith("genui/");
        return ROOT_METHODS.contains(method) || sensitiveFamily && !CONTROL_READS.contains(method)
                ? "taku.root" : "taku.control";
    }

    public static String denial(String method, Predicate<String> allowed) {
        return denial(method, false, allowed);
    }

    public static String denial(String method, boolean trusted, Predicate<String> allowed) {
        if (SIDEKICK_UI.contains(method)) return trusted ? null : "PERMISSION_DENIED";
        // Workspace leases and shared conversation stores have no third-party UID ownership.
        if (TRUSTED_WORKSPACES.contains(method)) return trusted ? null : "WORKSPACE_PERMISSION_DENIED";
        if (CREDENTIAL_METHODS.contains(method)) return trusted ? null : "PERMISSION_DENIED";
        if (method.startsWith("panels/") || method.startsWith("card-view/") ||
                method.startsWith("matter/") || method.equals("reply/read") || method.equals("reply/memory") || method.startsWith("decisions/") || method.startsWith("events/") ||
                TRUSTED_TASKS.contains(method)) {
            return trusted ? null : "PERMISSION_DENIED";
        }
        // App usage and daily budgets belong to the current user. A delegated scope is insufficient.
        if (method.equals("nativeContentWellbeing")) return trusted ? null : "PERMISSION_DENIED";
        // A frame is a picture of whatever app is on the owner's BScreen, like workspaces/inspectUi.
        if (method.equals("workspaces/frame")) return trusted ? null : "PERMISSION_DENIED";
        // Connectors reach the phone owner's accounts in other services: their mail, files and
        // calendar, and which accounts are connected. No app's grant extends to them.
        if (method.startsWith("connectors/")) return trusted ? null : "PERMISSION_DENIED";
        // Recognition can spend the owner’s quota and access a conversation attachment.
        if (method.startsWith("song/") && !CONTROL_READS.contains(method)) return trusted ? null : "PERMISSION_DENIED";
        if (isSharedGenUi(method) || isSharedSession(method)) return trusted ? null : "PERMISSION_DENIED";
        // Taku Proxy services spend the phone owner's Taku credits and read/write workspace files.
        if (method.startsWith("taku_service/")) return trusted ? null : "PERMISSION_DENIED";
        // A reply or composer change represents the user, even when an app has a root scope.
        if ((method.startsWith("requests/") || method.startsWith("composer/")) && !CONTROL_READS.contains(method))
            return trusted ? null : "PERMISSION_DENIED";
        // Taku Vault's provider methods forwarded for the Agent (VaultOpenAccess). An app calls the
        // Vault under its own UID instead, where it sees only its own packages' items.
        if (method.startsWith("vault/")) return trusted ? null : "PERMISSION_DENIED";
        // A ticket answers only the UID whose operation was already admitted, under either scope.
        if (method.startsWith("operation/"))
            return allowed.test("taku.control") || allowed.test("taku.root") ? null : "PERMISSION_DENIED";
        return allowed.test(requiredScope(method)) ? null : "PERMISSION_DENIED";
    }

    /** For a manageAssistant request: [operation] is the one it names, or "" when it cannot be read. */
    public static String managementDenial(String operation, boolean trusted, Predicate<String> allowed) {
        if (isSharedSession(operation)) return denial(operation, trusted, allowed);
        // The native MCP call uses the phone owner's shared credentials and conversation.
        if (!trusted && operation.equals("mcpServer/tool/call")) return "PERMISSION_DENIED";
        return denial("manageAssistant", trusted, allowed);
    }
}
