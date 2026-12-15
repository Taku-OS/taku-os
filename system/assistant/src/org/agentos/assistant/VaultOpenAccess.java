package org.agentos.assistant;

import android.content.Context;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

/**
 * `vault/<method>` on the Assistant's open-access provider: Taku Vault's own provider methods
 * (`content://org.taku.vault.open-access`) for the on-device Agent.
 *
 * <p>The Agent's tool processes run as UID 0 in SELinux domain taku_agent_worker, and the Vault
 * trusts UID 0 with internal/*, the broker's grant and plaintext-resolve methods. SELinux therefore
 * keeps the worker out of the Vault process altogether, and the Agent reaches the same settings,
 * policy, delete, audit, health and confirmation methods here instead. Trusted callers only
 * ({@link AgentOpenAccessPolicy#denial}); an app calls the Vault directly under its own UID. The
 * Vault sees this provider (system UID), so it applies the same validation and the same on-screen
 * user confirmation as for ADB shell, and internal/* is never forwarded.
 */
public final class VaultOpenAccess {
    static final String PREFIX = "vault/";
    private static final String VAULT = "content://org.taku.vault.open-access";

    private VaultOpenAccess() {}

    /** The Vault method a forwarded call names, or null when it must not be forwarded. */
    public static String vaultMethod(String method) {
        if (method == null || !method.startsWith(PREFIX)) return null;
        String inner = method.substring(PREFIX.length());
        if (inner.isEmpty() || inner.startsWith("internal/") || inner.startsWith("/")) return null;
        return inner;
    }

    /** Forwards one call and returns the Vault's own `{ok, result | code, message}` envelope. */
    static JSONObject call(Context context, String method, String arg) throws Exception {
        String inner = vaultMethod(method);
        if (inner == null) return error("PERMISSION_DENIED", "internal/* Vault methods are for the broker only");
        long identity = Binder.clearCallingIdentity();
        try {
            Bundle reply = context.getContentResolver().call(Uri.parse(VAULT), inner, arg, null);
            String raw = reply == null ? null : reply.getString("result");
            if (raw == null) return error("VAULT_UNAVAILABLE", "Taku Vault did not answer");
            return new JSONObject(raw);
        } catch (IllegalArgumentException | SecurityException unavailable) {
            return error("VAULT_UNAVAILABLE", "Taku Vault is not available");
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static JSONObject error(String code, String message) throws Exception {
        return new JSONObject().put("ok", false).put("code", code).put("message", message);
    }
}
