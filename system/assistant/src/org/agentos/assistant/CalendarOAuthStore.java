package org.agentos.assistant;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/** Hardware-backed AES-256-GCM store for Google Calendar API OAuth credentials and tokens. */
final class CalendarOAuthStore {
    private static final String ALIAS = "taku-calendar-oauth-v1";
    private static final String FILE_NAME = "session.enc";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final long PENDING_TTL_MS = 10 * 60_000L;
    private static final long REFRESH_SKEW_MS = 60_000L;

    private static final class Pending {
        final String state, verifier, redirectUri;
        final long createdAtMs;
        Pending(String state, String verifier, String redirectUri, long createdAtMs) {
            this.state = state; this.verifier = verifier; this.redirectUri = redirectUri; this.createdAtMs = createdAtMs;
        }
    }

    private static Pending pending;
    private static long sessionVersion;
    private static Refresh refreshing;

    private record Refresh(long version, CompletableFuture<String> token) {}

    static synchronized JSONObject status(Context context) throws Exception {
        JSONObject stored = load(context);
        boolean configured = stored != null && !stored.optString("clientId", "").isEmpty() && !stored.optString("clientSecret", "").isEmpty();
        boolean authorized = configured && !stored.optString("refreshToken", "").isEmpty();
        boolean verified = authorized && stored.optBoolean("accountVerified");
        JSONObject out = new JSONObject().put("configured", configured).put("authorized", authorized)
                .put("accountVerified", verified);
        if (stored != null && !stored.optString("accountEmail", "").isEmpty())
            out.put("accountEmail", stored.getString("accountEmail"));
        if (authorized && stored.optLong("expiresAtMs", 0L) > 0L)
            out.put("expiresAtMs", stored.getLong("expiresAtMs"));
        return out;
    }

    static synchronized JSONObject configure(Context context, JSONObject in) throws Exception {
        String clientId = CalendarGoogleApi.validClientId(in.optString("clientId", ""));
        String clientSecret = CalendarGoogleApi.validClientSecret(in.optString("clientSecret", ""));
        String accountEmail = in.has("accountEmail") && !in.optString("accountEmail", "").isBlank()
                ? CalendarLogic.email(in.getString("accountEmail")) : "";
        JSONObject stored = load(context);
        JSONObject next = new JSONObject().put("clientId", clientId).put("clientSecret", clientSecret);
        if (!accountEmail.isEmpty()) next.put("accountEmail", accountEmail);
        if (stored != null && clientId.equals(stored.optString("clientId", ""))
                && clientSecret.equals(stored.optString("clientSecret", "")) && !stored.optString("refreshToken", "").isEmpty()
                && (accountEmail.isEmpty() || accountEmail.equalsIgnoreCase(stored.optString("accountEmail", "")))) {
            next.put("refreshToken", stored.getString("refreshToken"));
            next.put("accountVerified", stored.optBoolean("accountVerified"));
            if (!stored.optString("accessToken", "").isEmpty()) next.put("accessToken", stored.getString("accessToken"));
            if (stored.optLong("expiresAtMs", 0L) > 0L) next.put("expiresAtMs", stored.getLong("expiresAtMs"));
            if (accountEmail.isEmpty() && !stored.optString("accountEmail", "").isEmpty())
                next.put("accountEmail", stored.getString("accountEmail"));
        }
        save(context, next);
        pending = null;
        sessionVersion++;
        return status(context);
    }

    static synchronized JSONObject start(Context context, JSONObject in) throws Exception {
        JSONObject stored = load(context);
        if (stored == null || stored.optString("clientId", "").isEmpty())
            throw new IllegalArgumentException("CALENDAR_OAUTH_NOT_CONFIGURED");
        String redirect = in.has("redirectUri") ? CalendarGoogleApi.validRedirectUri(in.getString("redirectUri"))
                : "http://127.0.0.1:8765/callback";
        String state = CalendarGoogleApi.randomUrlSafe(24);
        String verifier = CalendarGoogleApi.randomUrlSafe(48);
        String authUrl = CalendarGoogleApi.buildAuthUrl(stored.getString("clientId"), redirect, state, verifier);
        pending = new Pending(state, verifier, redirect, System.currentTimeMillis());
        return new JSONObject().put("authUrl", authUrl).put("state", state).put("redirectUri", redirect);
    }

    static JSONObject complete(Context context, JSONObject in) throws Exception {
        JSONObject stored;
        Pending attempt;
        long version;
        long now = System.currentTimeMillis();
        synchronized (CalendarOAuthStore.class) {
            stored = load(context);
            if (stored == null || stored.optString("clientId", "").isEmpty() || stored.optString("clientSecret", "").isEmpty())
                throw new IllegalArgumentException("CALENDAR_OAUTH_NOT_CONFIGURED");
            if (pending == null || now - pending.createdAtMs > PENDING_TTL_MS) {
                pending = null;
                throw new IllegalArgumentException("CALENDAR_OAUTH_STATE_EXPIRED");
            }
            if (!pending.state.equals(in.optString("state", "").trim()))
                throw new IllegalArgumentException("CALENDAR_OAUTH_STATE_INVALID");
            attempt = pending;
            version = sessionVersion;
        }
        String expected = in.has("accountEmail") && !in.optString("accountEmail", "").isBlank()
                ? CalendarLogic.email(in.getString("accountEmail")) : stored.optString("accountEmail", "");
        String code = in.optString("code", "").trim();
        CalendarGoogleApi.Connection connection = url -> (HttpURLConnection) url.openConnection();
        CalendarGoogleApi.TokenSet tokens = CalendarGoogleApi.exchangeCode(
                stored.getString("clientId"), stored.getString("clientSecret"),
                code, attempt.verifier, attempt.redirectUri, now, connection);
        String account = CalendarGoogleApi.verifiedAccountEmail(tokens.accessToken(), expected, connection);
        synchronized (CalendarOAuthStore.class) {
            if (attempt != pending || version != sessionVersion)
                throw new CalendarGoogleApi.ApiError("CALENDAR_OAUTH_SESSION_CHANGED");
            stored.put("accessToken", tokens.accessToken()).put("refreshToken", tokens.refreshToken()).put("expiresAtMs", tokens.expiresAtMs());
            stored.put("accountEmail", account).put("accountVerified", true);
            save(context, stored);
            pending = null;
            sessionVersion++;
            return status(context);
        }
    }

    static synchronized JSONObject clear(Context context) throws Exception {
        pending = null;
        File file = sessionFile(context);
        if (file.exists() && !file.delete()) throw new IOException("CALENDAR_OAUTH_CLEAR_FAILED");
        sessionVersion++;
        return new JSONObject().put("configured", false).put("authorized", false).put("accountVerified", false);
    }

    static String validAccessToken(Context context, String expectedEmail) throws Exception {
        JSONObject stored;
        Refresh refresh;
        boolean startRefresh;
        long now = System.currentTimeMillis();
        synchronized (CalendarOAuthStore.class) {
            stored = load(context);
            if (expectedEmail != null && (stored == null || !stored.optBoolean("accountVerified")
                    || !expectedEmail.equalsIgnoreCase(stored.optString("accountEmail", ""))))
                return null;
            if (stored == null || stored.optString("refreshToken", "").isEmpty())
                throw new CalendarGoogleApi.ApiError("CALENDAR_OAUTH_REQUIRED");
            String access = stored.optString("accessToken", "");
            long expires = stored.optLong("expiresAtMs", 0L);
            if (!access.isEmpty() && expires - now > REFRESH_SKEW_MS) return access;
            startRefresh = refreshing == null || refreshing.version != sessionVersion;
            if (startRefresh) refreshing = new Refresh(sessionVersion, new CompletableFuture<>());
            refresh = refreshing;
        }
        if (startRefresh) refreshAccessToken(context, stored, now, refresh);
        try {
            String access = refresh.token.get();
            synchronized (CalendarOAuthStore.class) {
                if (refresh.version != sessionVersion)
                    throw new CalendarGoogleApi.ApiError("CALENDAR_OAUTH_SESSION_CHANGED");
            }
            return access;
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            throw failure;
        }
    }

    private static void refreshAccessToken(Context context, JSONObject stored, long now, Refresh refresh) {
        try {
            CalendarGoogleApi.TokenSet result = CalendarGoogleApi.refreshAccessToken(
                    stored.getString("clientId"), stored.getString("clientSecret"),
                    stored.getString("refreshToken"), now, url -> (HttpURLConnection) url.openConnection());
            synchronized (CalendarOAuthStore.class) {
                if (refresh.version != sessionVersion)
                    throw new CalendarGoogleApi.ApiError("CALENDAR_OAUTH_SESSION_CHANGED");
                stored.put("accessToken", result.accessToken()).put("refreshToken", result.refreshToken()).put("expiresAtMs", result.expiresAtMs());
                save(context, stored);
            }
            refresh.token.complete(result.accessToken());
        } catch (Exception failure) {
            refresh.token.completeExceptionally(failure);
        } catch (Error fatal) {
            refresh.token.completeExceptionally(fatal);
            throw fatal;
        } finally {
            synchronized (CalendarOAuthStore.class) {
                if (refreshing == refresh) refreshing = null;
            }
        }
    }

    private static File sessionFile(Context context) {
        return new File(new File(context.getFilesDir(), "calendar_oauth"), FILE_NAME);
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return (SecretKey) ks.getKey(ALIAS, null);
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return gen.generateKey();
    }

    private static void save(Context context, JSONObject data) throws Exception {
        File file = sessionFile(context);
        File dir = file.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("CALENDAR_OAUTH_STORAGE_UNAVAILABLE");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8));
        File tmp = new File(dir, FILE_NAME + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(iv); out.write(encrypted); out.getFD().sync();
        }
        try { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException fallback) { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }

    private static JSONObject load(Context context) throws Exception {
        File file = sessionFile(context);
        if (!file.isFile()) return null;
        byte[] raw = Files.readAllBytes(file.toPath());
        if (raw.length <= IV_BYTES + 16 || raw.length > 64 * 1024) return null;
        byte[] iv = new byte[IV_BYTES];
        System.arraycopy(raw, 0, iv, 0, IV_BYTES);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
        byte[] plain = cipher.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
        return new JSONObject(new String(plain, StandardCharsets.UTF_8));
    }

    private CalendarOAuthStore() {}
}
