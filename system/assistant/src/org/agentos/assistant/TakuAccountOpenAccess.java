package org.agentos.assistant;

import static org.agentos.assistant.OpenAccessInput.only;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import org.json.JSONObject;

/**
 * `taku_account/<action>` (or `taku_account_<action>`) on the open-access provider, once
 * {@link AgentOpenAccessPolicy#denial} has admitted the caller. These run on the provider's Binder
 * threads, so a balance refresh is only started here; `status` reports how it ends.
 */
final class TakuAccountOpenAccess {
    private static final int MAX_PASSWORD_BYTES = 4096;

    private TakuAccountOpenAccess() {}

    /** [agent]: the caller is root, system or shell, which may name a password file. */
    static JSONObject execute(Context context, TakuAuthManager manager, String method, JSONObject input, boolean agent)
            throws Exception {
        switch (method.substring("taku_account/".length())) {
            case "status":
                only(input);
                return manager.status();
            case "login_password": {
                only(input, "email", "password", "passwordFile");
                String password = input.optString("password", "");
                if (password.isEmpty() && input.has("passwordFile")) {
                    if (!agent) throw new IOException("ERR_INVALID_ARGUMENT");
                    password = readPasswordFile(input.optString("passwordFile", "").trim());
                }
                return manager.loginWithPassword(input.optString("email", ""), password);
            }
            case "send_email_code":
                only(input, "email");
                return manager.sendEmailCode(input.optString("email", ""));
            case "login_email_code":
                only(input, "email", "code");
                return manager.loginWithEmailCode(input.optString("email", ""), input.optString("code", ""));
            case "login_oauth_start":
                return startOAuth(context, manager, input);
            case "refresh":
                only(input);
                return manager.requestAccountRefresh();
            case "logout":
                only(input);
                return manager.logout();
            case "cancel_oauth":
                only(input);
                manager.cancelOAuth();
                return manager.status();
            case "clear_expired":
                only(input);
                manager.clearExpired();
                return manager.status();
            default:
                throw new IOException("UNKNOWN_METHOD");
        }
    }

    private static JSONObject startOAuth(Context context, TakuAuthManager manager, JSONObject input) throws Exception {
        only(input, "redirectUri", "redirect_uri", "launchBrowser");
        if (input.has("launchBrowser") && !(input.get("launchBrowser") instanceof Boolean)) {
            throw new IOException("ERR_INVALID_ARGUMENT");
        }
        String redirectUri = input.has("redirectUri")
                ? input.optString("redirectUri", "")
                : input.optString("redirect_uri", "");
        JSONObject started = manager.startGoogleOAuth(redirectUri.isEmpty() ? null : redirectUri);
        if (input.optBoolean("launchBrowser", false)) {
            boolean launched = false;
            try {
                context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(started.getString("authorizeUrl")))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                launched = true;
            } catch (Exception ignored) {
                // Reported as browserLaunched:false; the caller still has the URL to open.
            }
            started.put("browserLaunched", launched);
        }
        return started;
    }

    /**
     * Reads a shell-supplied password file without ever buffering more than the limit: only a
     * regular file is accepted (not /dev/zero or a FIFO), and anything longer, missing or
     * unreadable is `ERR_INVALID_ARGUMENT`.
     */
    private static String readPasswordFile(String path) throws IOException {
        if (path.isEmpty()) throw new IOException("ERR_INVALID_ARGUMENT");
        Path file = Paths.get(path);
        byte[] raw = null;
        try {
            if (!Files.isRegularFile(file)) throw new IOException("ERR_INVALID_ARGUMENT");
            try (InputStream in = Files.newInputStream(file)) {
                raw = in.readNBytes(MAX_PASSWORD_BYTES + 1);
            }
            if (raw.length > MAX_PASSWORD_BYTES) throw new IOException("ERR_INVALID_ARGUMENT");
            return new String(raw, StandardCharsets.UTF_8).replaceAll("[\\r\\n]+$", "");
        } catch (IOException | RuntimeException failure) {
            if ("ERR_INVALID_ARGUMENT".equals(failure.getMessage())) throw (IOException) failure;
            throw new IOException("ERR_INVALID_ARGUMENT");
        } finally {
            if (raw != null) Arrays.fill(raw, (byte) 0);
        }
    }
}
