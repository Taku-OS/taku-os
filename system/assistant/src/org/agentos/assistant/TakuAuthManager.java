package org.agentos.assistant;

import android.content.Context;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import javax.crypto.BadPaddingException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Single authoritative owner of the Taku Account lifecycle on Taku OS.
 * Implements the TLC-verified TakuCreditsProvider statechart:
 * locked_boot, signed_out, oauth_pending, signed_in, refreshing, expired.
 */
final class TakuAuthManager {
    private static final String TAG = "TakuAuthManager";
    static final String STATE_SETTING = "taku_account_state";
    static final String STATE_LOCKED_BOOT = "locked_boot";
    static final String STATE_SIGNED_OUT = "signed_out";
    static final String STATE_OAUTH_PENDING = "oauth_pending";
    static final String STATE_SIGNED_IN = "signed_in";
    static final String STATE_REFRESHING = "refreshing";
    static final String STATE_EXPIRED = "expired";

    /**
     * Where Google sign-in returns. auth.taku.ai's redirect allow list holds exactly this address:
     * for any other (another scheme or path, or this one with a query) it sends the browser to
     * https://taku.ai instead, and the sign-in never comes back. So the address carries nothing of
     * the sign-in; PKCE binds the returned code to it (only the verifier held here exchanges it).
     */
    static final String DEFAULT_REDIRECT_URI = "taku://auth/callback";
    static final long REFRESH_BUFFER_MS = 5 * 60_000L;
    static final long PKCE_TTL_MS = 10 * 60_000L;
    /** How long a sent email code stays the one to type before another may be sent. */
    static final long EMAIL_CODE_RESEND_MS = 60_000L;
    private static final String PRIORITY_HINT = "低于 BYOK 与个人订阅";

    interface PublicStateSink {
        void publish(String key, String jsonValue);
    }

    interface BrokerSync {
        void activate() throws Exception;
        void deactivate() throws Exception;
    }

    private static final class PendingPkce {
        final String codeVerifier;
        final String redirectUri;
        final long createdAtMs;

        final boolean fromConnectors;

        PendingPkce(String codeVerifier, String redirectUri, long createdAtMs, boolean fromConnectors) {
            this.fromConnectors = fromConnectors;
            this.codeVerifier = codeVerifier;
            this.redirectUri = redirectUri;
            this.createdAtMs = createdAtMs;
        }
    }

    /**
     * One emailed-code sign-in: the address, and whether its code is being sent or checked. The
     * network calls run on [accountWorker]; callers read the outcome from [status].
     */
    private static final class EmailCodeAttempt {
        final String email;
        boolean sending;
        boolean verifying;
        /** The last send or check failure, cleared when the next one starts. */
        String error;
        /** When another code may be sent; 0 until one has been. */
        long resendAtMs;

        EmailCodeAttempt(String email) {
            this.email = email;
        }

        String state() {
            if (verifying) return "verifying";
            if (sending) return "sending";
            if (error != null) return "failed";
            return resendAtMs > 0 ? "sent" : "idle";
        }
    }

    private static final class JwtClaims {
        final String sub;
        final long expiresAtMs;

        JwtClaims(String sub, long expiresAtMs) {
            this.sub = sub;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static volatile TakuAuthManager instance;

    static TakuAuthManager get(Context context) {
        TakuAuthManager existing = instance;
        if (existing != null) return existing;
        synchronized (TakuAuthManager.class) {
            if (instance == null) {
                Context appContext = context.getApplicationContext();
                UserManager userManager = appContext.getSystemService(UserManager.class);
                instance =
                        new TakuAuthManager(
                                new TakuAccountStore(appContext.getFilesDir()),
                                new TakuAccountClient.HttpClient(),
                                System::currentTimeMillis,
                                () -> userManager == null || userManager.isUserUnlocked(),
                                (key, value) -> {
                                    try {
                                        Settings.Global.putString(appContext.getContentResolver(), key, value);
                                    } catch (Exception ignored) {
                                        // Best-effort public projection; session truth remains in Keystore.
                                    }
                                },
                                new BrokerSync() {
                                    @Override
                                    public void activate() throws Exception {
                                        NativeClient.exchange(brokerRequest("activate"));
                                    }

                                    @Override
                                    public void deactivate() throws Exception {
                                        NativeClient.exchange(brokerRequest("deactivate"));
                                    }
                                });
            }
            return instance;
        }
    }

    private final TakuAccountStore store;
    private final TakuAccountClient client;
    private final LongSupplier clock;
    private final BooleanSupplier unlockedSupplier;
    private final PublicStateSink publicStateSink;
    private final BrokerSync brokerSync;
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();
    /** Serializes broker IPC; never held together with [lock] while waiting on the broker. */
    private final Object brokerLock = new Object();
    /**
     * One [reconcileBroker] pass running and at most one waiting. A pass reads the desired state
     * when it starts, so the waiting one already covers every request made meanwhile.
     */
    private final ExecutorService brokerWorker = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), r -> {
                Thread thread = new Thread(r, "taku-account-broker-sync");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());
    /**
     * The first balance of each sign-in and the refreshes callers do not wait for; apart from
     * [brokerWorker] so a slow broker never delays them. One [runBalanceRequest] running and at
     * most one waiting. The waiting one carries nothing of any session: it looks up the newest
     * request, and the session to make it for, when it starts.
     */
    private final ExecutorService balanceWorker = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), r -> {
                Thread thread = new Thread(r, "taku-account-balance");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());
    /**
     * Email-code sends and checks. They reach the account service, which can be slow, so they
     * never run on a provider Binder thread: one at a time, and at most two waiting (a send and a
     * check; [emailCode] admits no duplicates).
     */
    private final ExecutorService accountWorker = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2), r -> {
                Thread thread = new Thread(r, "taku-account-email-code");
                thread.setDaemon(true);
                return thread;
            });

    private String authState = STATE_LOCKED_BOOT;
    private boolean unlocked;
    private boolean providerRegistered;
    /**
     * The broker's taku-credits registration may differ from this owner's state: set by every
     * sign-in, sign-out, expiry and first load, cleared once the broker confirms the desired
     * state (registered with a session, removed without one).
     */
    private boolean brokerDirty = true;
    private boolean transientOffline;
    private TakuAccountStore.Session currentSession;
    private PendingPkce pendingPkce;
    private EmailCodeAttempt emailCode;
    private Double cachedCreditsBalance;
    private TakuAccountClient.BalancePoolsInfo cachedCreditsPools;
    private long creditsUpdatedAtMs;
    /** Numbers balance and token requests in the order they start; a session change takes one too. */
    private long lastRequest;
    /**
     * Balance requests up to this number are settled: one of them or a later one answered or
     * failed, or the session they were made for ended. Their results are dropped, so no balance
     * outlives its account.
     */
    private long settledBalanceRequest;
    /** The newest request handed to [balanceWorker], pending until settled; 0 when this session has none. */
    private long backgroundBalanceRequest;
    /** Why the last settled balance request of this session failed; null when it did not. */
    private String balanceError;
    /**
     * The request [transientOffline] comes from. Token refreshes move this but not
     * [settledBalanceRequest]: they say whether the account is reachable, not what it holds.
     */
    private long settledConnectivityRequest;
    /** Names the current session: every sign-in, sign-out and expiry starts another. */
    private long sessionGeneration;
    private java.util.function.Consumer<TakuAccountStore.Session> relayRetirement = session -> {};

    private java.util.function.Consumer<TakuAccountStore.Session> relayActivation = session -> {};

    void setRelayLifecycle(java.util.function.Consumer<TakuAccountStore.Session> retire,
            java.util.function.Consumer<TakuAccountStore.Session> activate) {
        synchronized (lock) {
            relayRetirement = retire;
            relayActivation = activate;
        }
    }

    TakuAccountStore.Session relaySession() {
        ensureUnlockedLoaded();
        synchronized (lock) {
            return unlocked && unlockedSupplier.getAsBoolean() ? currentSession : null;
        }
    }

    private void retireRelayLocked() {
        if (currentSession != null) relayRetirement.accept(currentSession);
    }
    private CompletableFuture<String> refreshInFlight;
    /** The newest request waiting on [refreshInFlight], whose outcome counts as that request's. */
    private long refreshRequest;

    TakuAuthManager(
            TakuAccountStore store,
            TakuAccountClient client,
            LongSupplier clock,
            BooleanSupplier unlockedSupplier,
            PublicStateSink publicStateSink,
            BrokerSync brokerSync) {
        this.store = store;
        this.client = client;
        this.clock = clock;
        this.unlockedSupplier = unlockedSupplier;
        this.publicStateSink = publicStateSink;
        this.brokerSync = brokerSync;
    }

    /**
     * Loads the session for request paths (status, token, account actions) without waiting on the
     * broker: a pending registration change is handed to the broker worker instead.
     */
    void ensureUnlockedLoaded() {
        if (!unlockedSupplier.getAsBoolean()) return;
        try {
            synchronized (lock) {
                if (!unlocked) loadSessionLocked();
            }
        } catch (Exception ignored) {
            // Requests observe locked_boot and retry the load on their next call.
        }
        reconcileBrokerAsync();
    }

    /**
     * Boot, unlock and the broker's periodic observer-service start: loads the session if needed
     * and pushes any pending taku-credits registration change on the calling (background) thread.
     */
    void onUserUnlocked() throws Exception {
        synchronized (lock) {
            if (!unlockedSupplier.getAsBoolean()) {
                authState = STATE_LOCKED_BOOT;
                providerRegistered = false;
                publishLockedStateLocked();
                return;
            }
            if (!unlocked) {
                loadSessionLocked();
            }
        }
        reconcileBroker();
    }

    /**
     * Reads session.enc once after unlock. A blob that can never decrypt or parse again (a
     * Keystore reset, a lost key, tampering) is removed and reported as expired so the user can
     * sign in again; any other failure leaves the account locked and is retried on the next call.
     */
    private void loadSessionLocked() throws Exception {
        if (!store.exists()) {
            unlocked = true;
            authState = STATE_SIGNED_OUT;
            providerRegistered = false;
            currentSession = null;
            brokerDirty = true;
            publishStateLocked();
            return;
        }
        TakuAccountStore.Session loadedSession;
        try {
            loadedSession = store.read();
        } catch (Exception failure) {
            if (!isUnreadableSession(failure)) throw failure;
            try {
                store.clear();
            } catch (Exception ignored) {
                // A file that cannot be removed is still never trusted again in this process.
            }
            unlocked = true;
            currentSession = null;
            providerRegistered = false;
            brokerDirty = true;
            transientOffline = false;
            authState = STATE_EXPIRED;
            publishStateLocked();
            return;
        }
        unlocked = true;
        currentSession = loadedSession;
        brokerDirty = true;
        transientOffline = false;
        if (needsRefreshLocked(loadedSession)) {
            authState = STATE_REFRESHING;
            startRefreshFlightLocked(++lastRequest);
        } else {
            authState = STATE_SIGNED_IN;
        }
        publishStateLocked();
    }

    static boolean isUnreadableSession(Throwable failure) {
        return failure instanceof BadPaddingException
                || failure instanceof InvalidKeyException
                || failure instanceof JSONException
                || failure instanceof IllegalArgumentException
                || failure instanceof IllegalStateException;
    }

    JSONObject status() throws Exception {
        ensureUnlockedLoaded();
        synchronized (lock) {
            return buildCallerStatusLocked();
        }
    }

    JSONObject startGoogleOAuth(String redirectUri) throws Exception {
        return startGoogleOAuth(redirectUri, false);
    }

    // The return destination belongs to this attempt, never to the incoming browser URL.
    boolean pendingFromConnectors() {
        synchronized (lock) {
            return pendingPkce != null && pendingPkce.fromConnectors;
        }
    }

    JSONObject startGoogleOAuth(String redirectUri, boolean fromConnectors) throws Exception {
        requireUnlocked();
        String normalizedRedirect = normalizeRedirectUri(redirectUri);
        byte[] verifierRaw = new byte[32];
        random.nextBytes(verifierRaw);
        String codeVerifier = Base64.getUrlEncoder().withoutPadding().encodeToString(verifierRaw);
        String codeChallenge = sha256Base64Url(codeVerifier);
        long now = clock.getAsLong();

        synchronized (lock) {
            if (!STATE_SIGNED_OUT.equals(authState) && !STATE_EXPIRED.equals(authState) && !STATE_OAUTH_PENDING.equals(authState)) {
                throw new IOException("ERR_ALREADY_SIGNED_IN");
            }
            if (emailCode != null && emailCode.verifying) emailCode = null;
            pendingPkce = new PendingPkce(codeVerifier, normalizedRedirect, now, fromConnectors);
            authState = STATE_OAUTH_PENDING;
            publishStateLocked();
        }

        String authorizeUrl =
                client.authUrl()
                        + "/auth/v1/authorize?provider=google"
                        + "&redirect_to=" + urlEncode(normalizedRedirect)
                        + "&code_challenge=" + urlEncode(codeChallenge)
                        + "&code_challenge_method=s256"
                        + "&prompt=select_account";
        return new JSONObject()
                .put("authState", STATE_OAUTH_PENDING)
                .put("authorizeUrl", authorizeUrl)
                .put("redirectUri", normalizedRedirect);
    }

    void cancelOAuth() throws Exception {
        requireUnlocked();
        synchronized (lock) {
            if (STATE_OAUTH_PENDING.equals(authState)) {
                pendingPkce = null;
                authState = STATE_SIGNED_OUT;
                publishStateLocked();
            }
        }
    }

    JSONObject completeGoogleOAuthCallback(String callbackUrl) throws Exception {
        requireUnlocked();
        if (callbackUrl == null || callbackUrl.trim().isEmpty()) {
            throw new IOException("ERR_INVALID_ARGUMENT");
        }
        URI uri;
        try {
            uri = URI.create(callbackUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new IOException("ERR_OAUTH_CALLBACK_INVALID");
        }

        String rawFragment = uri.getRawFragment();
        if (rawFragment != null && (rawFragment.contains("access_token") || rawFragment.contains("refresh_token"))) {
            throw new IOException("ERR_IMPLICIT_FLOW_REJECTED");
        }

        // The return link carries nothing of this sign-in, and any page or app can open it. So a
        // refusal (the user backed out at Google) cannot be told from a forged one: it is reported
        // but leaves the sign-in waiting, for its code or the user's Cancel. A code only signs in
        // when it exchanges with this sign-in's PKCE verifier; one that does not (a forged or stale
        // code) fails without ending the sign-in, so the genuine code can still complete it.
        String errorParam = queryParam(uri.getRawQuery(), "error");
        boolean refused = errorParam != null && !errorParam.isEmpty();
        String code = queryParam(uri.getRawQuery(), "code");
        if (!refused && (code == null || code.isEmpty())) {
            throw new IOException("ERR_OAUTH_CALLBACK_INVALID");
        }

        PendingPkce pending;
        synchronized (lock) {
            pending = pendingPkce;
            if (pending == null || !STATE_OAUTH_PENDING.equals(authState)) {
                throw new IOException("ERR_OAUTH_STATE_INVALID");
            }
            URI expected = URI.create(pending.redirectUri);
            if (!sameCallbackEndpoint(expected, uri)) {
                throw new IOException("ERR_OAUTH_CALLBACK_INVALID");
            }
            if (refused) {
                throw new IOException("ERR_OAUTH_CANCELLED");
            }
            if (clock.getAsLong() - pending.createdAtMs > PKCE_TTL_MS) {
                pendingPkce = null;
                authState = STATE_SIGNED_OUT;
                publishStateLocked();
                throw new IOException("ERR_OAUTH_EXPIRED");
            }
        }

        // The exchange runs outside the lock while the page still offers Cancel, and a new Google
        // sign-in can replace this one meanwhile: the result commits only if this attempt is still
        // the pending one (verifyAndPersistLogin), which it then clears, so the code cannot be
        // replayed; the account service also accepts each code once.
        TakuAccountClient.SessionResult exchanged = client.exchangePkceCode(code, pending.codeVerifier);
        return verifyAndPersistLogin(exchanged, pending, null);
    }

    /**
     * Whether [attempt] is still the Google sign-in in progress. One that was canceled or replaced
     * is discarded without touching the newer state; one past its lifetime ends the sign-in.
     */
    private void requireCurrentAttemptLocked(PendingPkce attempt, EmailCodeAttempt emailAttempt) throws IOException {
        if (emailAttempt != null && (emailCode != emailAttempt || !emailAttempt.verifying)) {
            throw new IOException("ERR_NOT_SIGNED_IN");
        }
        if (attempt == null) return;
        if (pendingPkce != attempt || !STATE_OAUTH_PENDING.equals(authState)) {
            throw new IOException("ERR_OAUTH_STATE_INVALID");
        }
        if (clock.getAsLong() - attempt.createdAtMs > PKCE_TTL_MS) {
            pendingPkce = null;
            authState = STATE_SIGNED_OUT;
            publishStateLocked();
            throw new IOException("ERR_OAUTH_EXPIRED");
        }
    }

    /**
     * Emails a one-time sign-in code to an existing taku.ai account. New accounts are made on
     * taku.ai (registration checks the address first), so an unknown address is refused with
     * ERR_ACCOUNT_NOT_FOUND rather than creating one.
     */
    JSONObject sendEmailCode(String email) throws Exception {
        requireUnlocked();
        String normalizedEmail = normalizeEmail(email);
        if (normalizedEmail.isEmpty() || normalizedEmail.indexOf('@') <= 0) {
            throw new IOException("ERR_INVALID_ARGUMENT");
        }
        EmailCodeAttempt attempt;
        synchronized (lock) {
            EmailCodeAttempt current = emailCode;
            if (current != null && current.email.equals(normalizedEmail)
                    && (current.sending || current.verifying || clock.getAsLong() < current.resendAtMs)) {
                // The code on its way, or sent less than a minute ago, stays the one to type.
                return buildCallerStatusLocked();
            }
            attempt = current != null && current.email.equals(normalizedEmail)
                    ? current : new EmailCodeAttempt(normalizedEmail);
            attempt.sending = true;
            attempt.error = null;
            emailCode = attempt;
            publishStateLocked();
        }
        submitAccountWork(attempt, () -> runEmailCodeSend(attempt), () -> attempt.sending = false);
        synchronized (lock) {
            return buildCallerStatusLocked();
        }
    }

    private void runEmailCodeSend(EmailCodeAttempt attempt) {
        String failure = null;
        try {
            client.sendEmailCode(attempt.email);
        } catch (Exception error) {
            failure = errorCode(error);
        }
        synchronized (lock) {
            attempt.sending = false;
            if (emailCode != attempt) return;
            attempt.error = failure;
            // A refused or rate-limited send also waits: the service would refuse a sooner one.
            if (failure == null || "ERR_RATE_LIMITED".equals(failure)) {
                attempt.resendAtMs = clock.getAsLong() + EMAIL_CODE_RESEND_MS;
            }
            publishStateLocked();
        }
    }

    /**
     * Checks the code {@link #sendEmailCode} sent (spaces in the typed code are ignored) and signs
     * in with it. Returns at once; [status] reports `emailCode.state` "verifying" until the check
     * ends in signed_in or in "failed" with its error.
     */
    JSONObject loginWithEmailCode(String email, String code) throws Exception {
        requireUnlocked();
        String normalizedEmail = normalizeEmail(email);
        String digits = code == null ? "" : code.replaceAll("\\s+", "");
        if (normalizedEmail.isEmpty() || !digits.matches("[0-9]{6,10}")) {
            throw new IOException("ERR_INVALID_ARGUMENT");
        }
        EmailCodeAttempt attempt;
        synchronized (lock) {
            EmailCodeAttempt current = emailCode;
            if (current != null && current.verifying) {
                if (current.email.equals(normalizedEmail)) return buildCallerStatusLocked();
                throw new IOException("ERR_BUSY");
            }
            attempt = current != null && current.email.equals(normalizedEmail)
                    ? current : new EmailCodeAttempt(normalizedEmail);
            attempt.verifying = true;
            attempt.error = null;
            emailCode = attempt;
            publishStateLocked();
        }
        submitAccountWork(attempt, () -> runEmailCodeCheck(attempt, digits), () -> attempt.verifying = false);
        synchronized (lock) {
            return buildCallerStatusLocked();
        }
    }

    private void runEmailCodeCheck(EmailCodeAttempt attempt, String digits) {
        try {
            // A successful sign-in ends the attempt (verifyAndPersistLogin clears emailCode).
            verifyAndPersistLogin(client.verifyEmailCode(attempt.email, digits), null, attempt);
        } catch (Exception error) {
            synchronized (lock) {
                attempt.verifying = false;
                if (emailCode != attempt) return;
                attempt.error = errorCode(error);
                publishStateLocked();
            }
        }
    }

    private void submitAccountWork(EmailCodeAttempt attempt, Runnable work, Runnable undo) throws IOException {
        try {
            accountWorker.execute(work);
        } catch (RejectedExecutionException full) {
            synchronized (lock) {
                undo.run();
                publishStateLocked();
            }
            throw new IOException("ERR_BUSY");
        }
    }

    /** The stable code an account failure carries, as callers see it. */
    private static String errorCode(Throwable error) {
        String message = error.getMessage();
        return message != null && message.matches("[A-Z][A-Z0-9_]{1,63}") ? message : "ERR_TRANSIENT_OFFLINE";
    }

    JSONObject loginWithPassword(String email, String password) throws Exception {
        requireUnlocked();
        String normalizedEmail = normalizeEmail(email);
        if (normalizedEmail.isEmpty() || password == null || password.isEmpty()) {
            throw new IOException("ERR_INVALID_ARGUMENT");
        }
        TakuAccountClient.SessionResult result = client.signInWithPassword(normalizedEmail, password);
        return verifyAndPersistLogin(result, null, null);
    }

    void clearExpired() throws Exception {
        requireUnlocked();
        synchronized (lock) {
            if (STATE_EXPIRED.equals(authState)) {
                authState = STATE_SIGNED_OUT;
                currentSession = null;
                providerRegistered = false;
                clearAccountResultsLocked();
                publishStateLocked();
            }
        }
    }

    /** Returns the locally signed-in user's subject ID without performing any network refresh. */
    String getLocalAccountSubject() throws Exception {
        requireUnlocked();
        synchronized (lock) {
            if (currentSession == null) {
                if (STATE_EXPIRED.equals(authState)) {
                    throw new IOException("ERR_TOKEN_EXPIRED");
                }
                throw new IOException("ERR_NOT_SIGNED_IN");
            }
            String sub = currentSession.userId == null ? "" : currentSession.userId.trim();
            if (sub.isEmpty()) {
                throw new IOException("ERR_NOT_SIGNED_IN");
            }
            return sub;
        }
    }

    String getValidAccessToken(boolean forceRefresh) throws Exception {
        requireUnlocked();
        CompletableFuture<String> token;
        synchronized (lock) {
            token = accessTokenLocked(++lastRequest, forceRefresh);
        }
        return awaitRefresh(token);
    }

    /**
     * The access token for [request], begun under session [generation]. Once that session has ended
     * this fails, so work left over from one account neither uses nor refreshes the next one's session.
     */
    private String sessionAccessToken(long generation, long request, boolean forceRefresh) throws Exception {
        CompletableFuture<String> token;
        synchronized (lock) {
            requireSessionLocked(generation);
            token = accessTokenLocked(request, forceRefresh);
        }
        return awaitRefresh(token);
    }

    private void requireSignedInLocked() throws IOException {
        if (currentSession != null) return;
        throw new IOException(STATE_EXPIRED.equals(authState) ? "ERR_TOKEN_EXPIRED" : "ERR_NOT_SIGNED_IN");
    }

    /** Session [generation] is still the current one; otherwise says how it ended. */
    private void requireSessionLocked(long generation) throws IOException {
        requireSignedInLocked();
        if (generation != sessionGeneration) throw new IOException("ERR_SESSION_REPLACED");
    }

    /** The current session's token, or the refresh that will produce it; await it without [lock]. */
    private CompletableFuture<String> accessTokenLocked(long request, boolean forceRefresh) throws IOException {
        requireSignedInLocked();
        if (!forceRefresh && !needsRefreshLocked(currentSession)) {
            // Broker IPC never runs on a token request: the relay is waiting on this answer.
            if (brokerDirty) reconcileBrokerAsync();
            return CompletableFuture.completedFuture(currentSession.accessToken);
        }
        if (refreshInFlight != null) {
            refreshRequest = Math.max(refreshRequest, request);
            return refreshInFlight;
        }
        authState = STATE_REFRESHING;
        publishStateLocked();
        return startRefreshFlightLocked(request);
    }

    /** Refreshes the balance and returns the resulting state; the caller waits for the account service. */
    JSONObject refreshAccount() throws Exception {
        requireUnlocked();
        long generation;
        long request;
        synchronized (lock) {
            requireSignedInLocked();
            generation = sessionGeneration;
            request = ++lastRequest;
        }
        return refreshBalance(generation, request);
    }

    /**
     * Starts a balance refresh and returns at once. [status] reports `balanceRefresh.state`
     * "pending" until it ends in "idle" with the new balance or in "failed" with its error.
     */
    JSONObject requestAccountRefresh() throws Exception {
        requireUnlocked();
        synchronized (lock) {
            requireSignedInLocked();
            requestBalanceLocked();
            return buildCallerStatusLocked();
        }
    }

    /** Asks [balanceWorker] for the current session's balance, in place of a request still waiting. */
    private void requestBalanceLocked() {
        backgroundBalanceRequest = ++lastRequest;
        balanceWorker.execute(this::runBalanceRequest);
    }

    private void runBalanceRequest() {
        long generation;
        long request;
        synchronized (lock) {
            request = backgroundBalanceRequest;
            if (request <= settledBalanceRequest) return;
            generation = sessionGeneration;
        }
        try {
            refreshBalance(generation, request);
        } catch (Exception failure) {
            // Reported by [status]; a failed lookup never rolls back a verified login.
            Log.w(TAG, "Balance not refreshed", failure);
        }
    }

    /**
     * Carries out balance [request] for session [generation] and returns the state it leaves. If
     * that session has ended meanwhile, neither outcome is recorded or returned: the caller learns
     * how it ended instead of seeing the next account's state.
     */
    private JSONObject refreshBalance(long generation, long request) throws Exception {
        TakuAccountClient.BalanceInfo balance;
        try {
            balance = fetchSessionBalance(generation, request);
        } catch (Exception failure) {
            synchronized (lock) {
                requireSessionLocked(generation);
                recordBalanceFailureLocked(request, errorCode(failure));
            }
            throw failure;
        }
        synchronized (lock) {
            requireSessionLocked(generation);
            recordBalanceLocked(request, balance);
            return buildCallerStatusLocked();
        }
    }

    private TakuAccountClient.BalanceInfo fetchSessionBalance(long generation, long request) throws Exception {
        try {
            return client.fetchBalance(sessionAccessToken(generation, request, false));
        } catch (TakuAccountClient.UnauthorizedException unauthorized) {
            // Upstream worker/proxy returned 401: allow exactly one forced refresh & retry before failing.
            String refreshed = sessionAccessToken(generation, request, true);
            try {
                return client.fetchBalance(refreshed);
            } catch (TakuAccountClient.UnauthorizedException stillUnauthorized) {
                throw new IOException("ERR_TRANSIENT_OFFLINE");
            }
        }
    }

    /** Stores the balance [request] fetched, unless that request is already settled. */
    private void recordBalanceLocked(long request, TakuAccountClient.BalanceInfo balance) {
        if (request <= settledBalanceRequest) return;
        settledBalanceRequest = request;
        balanceError = null;
        cachedCreditsBalance = balance.availableCredits;
        cachedCreditsPools = balance.pools;
        creditsUpdatedAtMs = clock.getAsLong();
        recordConnectivityLocked(request, false);
        publishStateLocked();
    }

    /** Settles [request] as failed, unless it is already settled. */
    private void recordBalanceFailureLocked(long request, String error) {
        if (request <= settledBalanceRequest) return;
        settledBalanceRequest = request;
        balanceError = error;
        recordConnectivityLocked(request, true);
        publishStateLocked();
    }

    /**
     * Shows whether [request] reached the account service, unless a newer request has already told.
     * One request may report twice, its token refresh and then its balance; the later step stands.
     */
    private void recordConnectivityLocked(long request, boolean offline) {
        if (request < settledConnectivityRequest) return;
        settledConnectivityRequest = request;
        transientOffline = offline;
    }

    /**
     * Every session change comes through here: what the old session's requests showed goes, and
     * so does any result still on its way.
     */
    private void clearAccountResultsLocked() {
        long sessionChange = ++lastRequest;
        settledBalanceRequest = sessionChange;
        backgroundBalanceRequest = 0L;
        balanceError = null;
        cachedCreditsBalance = null;
        cachedCreditsPools = null;
        creditsUpdatedAtMs = 0L;
        recordConnectivityLocked(sessionChange, false);
    }

    JSONObject logout() throws Exception {
        requireUnlocked();
        CompletableFuture<String> staleFlight;
        synchronized (lock) {
            // The session file goes in the same transition as the generation bump, so a
            // concurrent sign-in can never save first and then lose its file to this logout.
            store.clear();
            retireRelayLocked();
            sessionGeneration++;
            staleFlight = refreshInFlight;
            refreshInFlight = null;
            pendingPkce = null;
            emailCode = null;
            currentSession = null;
            clearAccountResultsLocked();
            brokerDirty = true;
            authState = STATE_SIGNED_OUT;
            publishStateLocked();
        }
        if (staleFlight != null) {
            staleFlight.completeExceptionally(new IOException("ERR_NOT_SIGNED_IN"));
        }
        // A broker that is down keeps brokerDirty set; reconcileBroker retries on the next
        // unlock and on every observer-service start, so the provider cannot outlive the session.
        reconcileBroker();
        synchronized (lock) {
            return buildCallerStatusLocked();
        }
    }

    /**
     * Check the Google or email attempt before the user lookup and again under the
     * save lock. Logout or replacement can invalidate it during either network call.
     * Password sign-in has neither kind of attempt.
     *
     * Returns as soon as the session is saved. The broker registration and the first balance
     * follow in the background; [status] and the Settings projection report each as it lands.
     */
    private JSONObject verifyAndPersistLogin(
            TakuAccountClient.SessionResult sessionResult, PendingPkce googleAttempt,
            EmailCodeAttempt emailAttempt) throws Exception {
        synchronized (lock) {
            requireCurrentAttemptLocked(googleAttempt, emailAttempt);
        }
        JwtClaims claims = parseAndValidateJwt(sessionResult.accessToken);
        TakuAccountClient.UserInfo verifiedUser = client.verifyUser(sessionResult.accessToken);
        if (!claims.sub.equals(verifiedUser.userId)) {
            throw new IOException("ERR_USER_MISMATCH");
        }
        if (!sessionResult.userId.isEmpty() && !sessionResult.userId.equals(verifiedUser.userId)) {
            throw new IOException("ERR_USER_MISMATCH");
        }
        String resolvedEmail = !verifiedUser.email.isEmpty() ? verifiedUser.email : sessionResult.email;
        if (resolvedEmail.isEmpty()) {
            throw new IOException("ERR_INVALID_USER_RESPONSE");
        }
        long resolvedExpiresAtMs = Math.min(sessionResult.expiresAtMs, claims.expiresAtMs);
        long now = clock.getAsLong();
        TakuAccountStore.Session session =
                new TakuAccountStore.Session(
                        sessionResult.accessToken,
                        sessionResult.refreshToken,
                        resolvedExpiresAtMs,
                        verifiedUser.userId,
                        resolvedEmail,
                        now);
        CompletableFuture<String> staleFlight;
        JSONObject signedIn;
        synchronized (lock) {
            requireCurrentAttemptLocked(googleAttempt, emailAttempt);
            store.save(session);
            retireRelayLocked();
            sessionGeneration++;
            staleFlight = refreshInFlight;
            refreshInFlight = null;
            currentSession = session;
            relayActivation.accept(session);
            brokerDirty = true;
            // The broker has yet to confirm this session, whatever it confirmed for the last one.
            providerRegistered = false;
            pendingPkce = null;
            emailCode = null;
            clearAccountResultsLocked();
            authState = STATE_SIGNED_IN;
            requestBalanceLocked();
            publishStateLocked();
            signedIn = buildCallerStatusLocked();
        }
        if (staleFlight != null) {
            staleFlight.completeExceptionally(new IOException("ERR_SESSION_REPLACED"));
        }
        reconcileBrokerAsync();
        return signedIn;
    }

    private CompletableFuture<String> startRefreshFlightLocked(long request) {
        CompletableFuture<String> flight = new CompletableFuture<>();
        refreshInFlight = flight;
        refreshRequest = request;
        final long generation = sessionGeneration;
        final TakuAccountStore.Session baseSession = currentSession;
        Thread worker =
                new Thread(
                        () -> executeRefresh(flight, generation, baseSession),
                        "taku-account-refresh");
        worker.setDaemon(true);
        worker.start();
        return flight;
    }

    private void executeRefresh(
            CompletableFuture<String> flight,
            long generation,
            TakuAccountStore.Session baseSession) {
        try {
            TakuAccountClient.SessionResult refreshed = client.refreshSession(baseSession.refreshToken);
            JwtClaims claims = parseAndValidateJwt(refreshed.accessToken);
            if (!claims.sub.equals(baseSession.userId)) {
                throw new TakuAccountClient.PermanentAuthException("ERR_USER_MISMATCH");
            }
            String email = !refreshed.email.isEmpty() ? refreshed.email : baseSession.email;
            long resolvedExpiry = Math.min(refreshed.expiresAtMs, claims.expiresAtMs);
            TakuAccountStore.Session updated =
                    new TakuAccountStore.Session(
                            refreshed.accessToken,
                            refreshed.refreshToken,
                            resolvedExpiry,
                            baseSession.userId,
                            email,
                            clock.getAsLong(),
                            baseSession.relayGeneration);
            synchronized (lock) {
                if (generation != sessionGeneration || refreshInFlight != flight) {
                    flight.completeExceptionally(new IOException("ERR_NOT_SIGNED_IN"));
                    return;
                }
                store.save(updated);
                currentSession = updated;
                recordConnectivityLocked(refreshRequest, false);
                authState = STATE_SIGNED_IN;
                refreshInFlight = null;
                publishStateLocked();
            }
            flight.complete(updated.accessToken);
            reconcileBrokerAsync();
        } catch (TakuAccountClient.PermanentAuthException permanent) {
            // One transition: only the flight that still owns the current session may delete
            // session.enc and ask the broker to drop taku-credits. A refresh that lost to a newer
            // sign-in or logout must leave both alone.
            synchronized (lock) {
                if (generation != sessionGeneration || refreshInFlight != flight) {
                    flight.completeExceptionally(new IOException("ERR_NOT_SIGNED_IN"));
                    return;
                }
                try {
                    store.clear();
                } catch (Exception ignored) {
                    // Keep transitioning to expired regardless of disk state.
                }
                retireRelayLocked();
                sessionGeneration++;
                currentSession = null;
                clearAccountResultsLocked();
                brokerDirty = true;
                authState = STATE_EXPIRED;
                refreshInFlight = null;
                publishStateLocked();
            }
            // Drop taku-credits before answering, so no caller sees expired with the provider live.
            reconcileBroker();
            flight.completeExceptionally(new IOException("ERR_TOKEN_EXPIRED"));
        } catch (Exception transientFailure) {
            // Preserve session.enc and taku-credits provider on offline/5xx/429/timeout.
            synchronized (lock) {
                if (generation == sessionGeneration && refreshInFlight == flight) {
                    recordConnectivityLocked(refreshRequest, true);
                    if (currentSession != null) {
                        authState = STATE_SIGNED_IN;
                    }
                    refreshInFlight = null;
                    publishStateLocked();
                }
            }
            flight.completeExceptionally(new IOException("ERR_TRANSIENT_OFFLINE"));
        }
    }

    /**
     * Brings the broker's taku-credits registration in line with the current state. Each pass
     * reads the desired state when it starts, so a request queued by an older transition can never
     * undo a newer one: a stale expiry that runs after a new sign-in activates instead.
     */
    void reconcileBroker() {
        synchronized (brokerLock) {
            for (int attempt = 0; attempt < 3; attempt++) {
                boolean wantActive;
                long generation;
                synchronized (lock) {
                    if (!unlocked || !brokerDirty) return;
                    wantActive = currentSession != null && !STATE_EXPIRED.equals(authState);
                    generation = sessionGeneration;
                }
                boolean applied;
                try {
                    if (wantActive) brokerSync.activate(); else brokerSync.deactivate();
                    applied = true;
                } catch (Exception failure) {
                    // Still brokerDirty: the next status, token request or observer pass retries.
                    Log.w(TAG, "Broker did not " + (wantActive ? "register" : "remove") + " taku-credits", failure);
                    applied = false;
                }
                synchronized (lock) {
                    if (generation != sessionGeneration) continue;
                    if (applied) {
                        brokerDirty = false;
                        providerRegistered = wantActive;
                    } else if (!wantActive) {
                        providerRegistered = false;
                    }
                    publishStateLocked();
                    return;
                }
            }
        }
    }

    /** Runs [reconcileBroker] off the caller's thread when the broker may be out of date. */
    void reconcileBrokerAsync() {
        synchronized (lock) {
            if (!unlocked || !brokerDirty) return;
        }
        brokerWorker.execute(this::reconcileBroker);
    }

    private void requireUnlocked() throws IOException {
        ensureUnlockedLoaded();
        synchronized (lock) {
            if (!unlocked || !unlockedSupplier.getAsBoolean() || STATE_LOCKED_BOOT.equals(authState)) {
                throw new IOException("ERR_USER_LOCKED");
            }
        }
    }

    private boolean needsRefreshLocked(TakuAccountStore.Session session) {
        return session.expiresAtMs - clock.getAsLong() <= REFRESH_BUFFER_MS;
    }

    private void publishLockedStateLocked() {
        try {
            publicStateSink.publish(STATE_SETTING, buildPublicStatusLocked().toString());
        } catch (Exception ignored) {
        }
    }

    private void publishStateLocked() {
        try {
            publicStateSink.publish(STATE_SETTING, buildPublicStatusLocked().toString());
        } catch (Exception ignored) {
        }
    }

    private JSONObject buildPublicStatusLocked() throws Exception {
        JSONObject out = new JSONObject()
                .put("authState", authState)
                .put("userUnlocked", unlocked)
                .put("providerId", "taku-credits")
                .put("providerRegistered", providerRegistered && currentSession != null)
                .put("transientOffline", transientOffline)
                .put("priorityHint", PRIORITY_HINT);
        out.put("relayGeneration", currentSession == null ? JSONObject.NULL : currentSession.relayGeneration);
        if (currentSession != null && (STATE_SIGNED_IN.equals(authState) || STATE_REFRESHING.equals(authState))) {
            out.put("email", currentSession.email);
        } else {
            out.put("email", JSONObject.NULL);
        }
        if (cachedCreditsBalance != null) {
            out.put("creditsBalance", cachedCreditsBalance.doubleValue());
            out.put("creditsUpdatedAt", creditsUpdatedAtMs);
            out.put("creditsPools", serializeCreditsPools(cachedCreditsPools));
        } else {
            out.put("creditsBalance", JSONObject.NULL);
            out.put("creditsUpdatedAt", 0L);
            out.put("creditsPools", JSONObject.NULL);
        }
        return out;
    }

    private static Object serializeCreditsPools(TakuAccountClient.BalancePoolsInfo pools) throws Exception {
        if (pools == null || (pools.monthly == null && pools.extraUsage == null)) {
            return JSONObject.NULL;
        }
        JSONObject out = new JSONObject();
        if (pools.monthly != null) {
            out.put("monthly", new JSONObject()
                    .put("remaining", pools.monthly.remaining)
                    .put("cap", pools.monthly.cap)
                    .put("resetsAt", pools.monthly.resetsAt == null ? JSONObject.NULL : pools.monthly.resetsAt));
        }
        if (pools.extraUsage != null) {
            out.put("extraUsage", new JSONObject()
                    .put("remaining", pools.extraUsage.remaining)
                    .put("nextExpiryAt", pools.extraUsage.nextExpiryAt == null
                            ? JSONObject.NULL : pools.extraUsage.nextExpiryAt));
        }
        return out;
    }

    /**
     * What a caller of this manager sees: the public state, how its latest balance refresh went,
     * and the emailed-code sign-in in progress. That last one stays out of the Settings projection,
     * which every app can read: it names an address that is not signed in.
     */
    private JSONObject buildCallerStatusLocked() throws Exception {
        JSONObject out = buildPublicStatusLocked();
        boolean balancePending = backgroundBalanceRequest > settledBalanceRequest;
        String lastBalanceError = balancePending ? null : balanceError;
        out.put("balanceRefresh", new JSONObject()
                .put("state", balancePending ? "pending" : lastBalanceError != null ? "failed" : "idle")
                .put("error", lastBalanceError == null ? JSONObject.NULL : lastBalanceError));
        EmailCodeAttempt attempt = emailCode;
        if (attempt != null) {
            out.put("emailCode", new JSONObject()
                    .put("email", attempt.email)
                    .put("state", attempt.state())
                    .put("error", attempt.error == null ? JSONObject.NULL : attempt.error)
                    .put("resendAt", attempt.resendAtMs));
        } else {
            out.put("emailCode", JSONObject.NULL);
        }
        return out;
    }

    private static JSONObject brokerRequest(String action) throws Exception {
        return new JSONObject().put("op", "takuAccount").put("action", action);
    }

    private static String awaitRefresh(CompletableFuture<String> future) throws Exception {
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("ERR_TRANSIENT_OFFLINE", cause);
        }
    }

    private static JwtClaims parseAndValidateJwt(String token) throws IOException {
        if (token == null) throw new IOException("ERR_INVALID_JWT");
        String[] parts = token.trim().split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new IOException("ERR_INVALID_JWT");
        }
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
            JSONObject payload = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
            String sub = payload.optString("sub", "").trim();
            long expSec = payload.optLong("exp", 0L);
            if (sub.isEmpty() || expSec <= 0L) {
                throw new IOException("ERR_INVALID_JWT");
            }
            return new JwtClaims(sub, expSec * 1000L);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("ERR_INVALID_JWT");
        }
    }

    private static String normalizeRedirectUri(String redirectUri) throws IOException {
        String candidate = redirectUri == null || redirectUri.trim().isEmpty()
                ? DEFAULT_REDIRECT_URI
                : redirectUri.trim();
        URI parsed;
        try {
            parsed = URI.create(candidate);
        } catch (IllegalArgumentException e) {
            throw new IOException("ERR_INVALID_REDIRECT_URI");
        }
        if (!sameCallbackEndpoint(URI.create(DEFAULT_REDIRECT_URI), parsed)) {
            throw new IOException("ERR_INVALID_REDIRECT_URI");
        }
        return candidate;
    }

    private static boolean sameCallbackEndpoint(URI expected, URI actual) {
        return equalsIgnoreCase(expected.getScheme(), actual.getScheme())
                && equalsIgnoreCase(expected.getHost(), actual.getHost())
                && normalizePath(expected.getPath()).equals(normalizePath(actual.getPath()));
    }

    private static String normalizePath(String path) {
        return path == null || path.isEmpty() ? "/" : path;
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static String sha256Base64Url(String input) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String queryParam(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isEmpty()) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String decodedKey = URLDecoder.decode(k, StandardCharsets.UTF_8);
            if (key.equals(decodedKey)) {
                return eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }
}
