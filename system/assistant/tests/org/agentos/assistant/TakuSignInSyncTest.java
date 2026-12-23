package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONObject;

/**
 * A sign-in returns once its session is saved. The broker registration and the first balance follow
 * in the background, and neither may reach an account that has since signed out or been replaced.
 */
public final class TakuSignInSyncTest {
    private static final long NOW = 1_700_000_000_000L;
    private static final String ALICE = "alice@taku.ai";
    private static final String BOB = "bob@taku.ai";
    private static final double ALICE_CREDITS = 11;
    private static final double BOB_CREDITS = 22;

    private static final ExecutorService callers = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "caller");
        thread.setDaemon(true); // a failed check must not keep the test process alive
        return thread;
    });

    /** One slow call: the test sees it arrive, then lets it answer. */
    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void pass() {
            entered.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) throw new AssertionError("gate never released");
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
        }

        void awaitEntered(String what) throws Exception {
            check(entered.await(5, TimeUnit.SECONDS), what);
        }
    }

    /** The account service: every account exists, and its access token names it. */
    private static final class FakeAccounts implements TakuAccountClient {
        final Map<String, Gate> balanceGates = new ConcurrentHashMap<>();
        final List<String> balanceRequests = new CopyOnWriteArrayList<>();
        volatile RuntimeException balanceCrash;
        volatile IOException balanceFailure;
        /** Whose session each token refresh was for. */
        final List<String> refreshes = new CopyOnWriteArrayList<>();
        volatile Gate nextRefresh;
        volatile IOException refreshFailure = new TransientAuthException("ERR_TRANSIENT_OFFLINE");
        volatile double aliceCredits = ALICE_CREDITS;

        @Override public String authUrl() { return "https://auth.invalid"; }

        @Override public SessionResult signInWithPassword(String email, String password) { return session(email); }
        @Override public SessionResult exchangePkceCode(String code, String verifier) { return session(ALICE); }
        @Override public void sendEmailCode(String email) {}
        @Override public SessionResult verifyEmailCode(String email, String code) { return session(email); }

        @Override public SessionResult refreshSession(String refreshToken) throws IOException {
            String email = refreshToken.substring("refresh-".length());
            refreshes.add(email);
            IOException failure = refreshFailure;
            Gate gate = nextRefresh;
            nextRefresh = null;
            if (gate != null) gate.pass();
            if (failure != null) throw failure;
            SessionResult signedIn = session(email);
            return new SessionResult(refreshedToken(email), signedIn.refreshToken, signedIn.expiresAtMs,
                    signedIn.userId, signedIn.email);
        }

        @Override public UserInfo verifyUser(String accessToken) {
            String email = owner(accessToken);
            return new UserInfo(userId(email), email);
        }

        @Override public BalanceInfo fetchBalance(String accessToken) throws IOException {
            String email = owner(accessToken);
            double credits = email.equals(ALICE) ? aliceCredits : BOB_CREDITS;
            RuntimeException crash = balanceCrash;
            IOException failure = balanceFailure;
            Gate gate = balanceGates.remove(email);
            balanceRequests.add(email);
            if (gate != null) gate.pass();
            if (crash != null) throw crash;
            if (failure != null) throw failure;
            return new BalanceInfo(credits, credits, 0, 0, null);
        }

        private static SessionResult session(String email) {
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            long expiresAtSec = NOW / 1000 + 3600;
            String token = encoder.encodeToString("{}".getBytes(StandardCharsets.UTF_8)) + "."
                    + encoder.encodeToString(("{\"sub\":\"" + userId(email) + "\",\"exp\":" + expiresAtSec + "}")
                            .getBytes(StandardCharsets.UTF_8)) + ".sig";
            return new SessionResult(token, "refresh-" + email, expiresAtSec * 1000, userId(email), email);
        }

        private static String userId(String email) { return "id-" + email; }

        /** The same account as its sign-in token, but not the same token. */
        private static String refreshedToken(String email) { return session(email).accessToken + "-refreshed"; }

        private static String owner(String accessToken) {
            return accessToken.startsWith(session(ALICE).accessToken) ? ALICE : BOB;
        }
    }

    /** The broker: what it was told, in the order it finished. */
    private static final class FakeBroker implements TakuAuthManager.BrokerSync {
        final List<String> applied = new CopyOnWriteArrayList<>();
        volatile Gate nextActivation;
        volatile Exception failure;

        @Override public void activate() throws Exception {
            Gate gate = nextActivation;
            nextActivation = null;
            if (gate != null) gate.pass();
            if (failure != null) throw failure;
            applied.add("activate");
        }

        @Override public void deactivate() throws Exception {
            if (failure != null) throw failure;
            applied.add("deactivate");
        }

        String last() { return applied.isEmpty() ? "" : applied.get(applied.size() - 1); }
    }

    /** A signed-out account owner over its own session file. */
    private static final class Fixture implements AutoCloseable {
        final File directory = Files.createTempDirectory("taku-sign-in-sync").toFile();
        final FakeAccounts accounts = new FakeAccounts();
        final FakeBroker broker = new FakeBroker();
        final TakuAccountStore store;
        final TakuAuthManager manager;
        /** Every state shown in Settings, oldest first. */
        final List<String> published = new CopyOnWriteArrayList<>();

        Fixture() throws Exception {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            SecretKey key = generator.generateKey();
            store = new TakuAccountStore(directory, new TakuAccountStore.KeyProvider() {
                @Override public SecretKey getOrCreate() { return key; }
                @Override public void delete() {}
            });
            manager = new TakuAuthManager(store, accounts, () -> NOW, () -> true, (k, v) -> published.add(v), broker);
            manager.onUserUnlocked();
        }

        void awaitPublished(String what, Callable<Boolean> reached) throws Exception {
            for (int i = 0; i < 500; i++) {
                if (reached.call()) return;
                Thread.sleep(10);
            }
            throw new AssertionError(what + ": " + shown());
        }

        JSONObject shown() { return new JSONObject(published.get(published.size() - 1)); }
        boolean registered() { return shown().optBoolean("providerRegistered"); }
        double credits() { return shown().optDouble("creditsBalance", -1); }
        boolean signedOut() { return "signed_out".equals(shown().optString("authState")); }
        boolean everShowedCredits(double credits) {
            return published.stream().anyMatch(state -> new JSONObject(state).optDouble("creditsBalance", -1) == credits);
        }

        /**
         * Sign-in balances are fetched one at a time, so once Bob's has landed every earlier one
         * has been handled: whatever it was going to change is in [published].
         */
        void signInAsBobAndFinish() throws Exception {
            manager.loginWithPassword(BOB, "pw");
            awaitPublished("Bob's sign-in completes", () -> registered() && credits() == BOB_CREDITS);
        }

        void signInAsAliceAndFinish() throws Exception {
            manager.loginWithPassword(ALICE, "pw");
            awaitPublished("Alice's sign-in completes", () -> registered() && credits() == ALICE_CREDITS);
        }

        /** Starts a refresh whose balance request is held at [gate] and then answers 401. */
        Future<JSONObject> startRejectedRefresh(Gate gate) throws Exception {
            accounts.balanceGates.put(ALICE, gate);
            accounts.balanceFailure = new TakuAccountClient.UnauthorizedException("ERR_UNAUTHORIZED");
            Future<JSONObject> refresh = callers.submit(manager::refreshAccount);
            gate.awaitEntered("refresh in flight");
            accounts.balanceFailure = null;
            return refresh;
        }

        /** Every sign-in balance released so far has been handled, without starting another. */
        void awaitSignInBalances() throws Exception {
            Field worker = TakuAuthManager.class.getDeclaredField("balanceWorker");
            worker.setAccessible(true);
            ((ExecutorService) worker.get(manager)).submit(() -> {}).get(5, TimeUnit.SECONDS);
        }

        @Override public void close() throws Exception {
            store.clear();
            Files.deleteIfExists(directory.toPath());
        }
    }

    public static void main(String[] args) throws Exception {
        everySignInReturnsBeforeSlowServices();
        balanceDoesNotWaitForTheBroker();
        signOutDiscardsWorkInFlight();
        anotherAccountReplacesWorkInFlight();
        refreshCannotCrossAccounts();
        rejectedBalanceCannotRefreshAnotherAccount();
        newerBalanceWins();
        olderBalanceCannotHideANewerFailure();
        olderTokenRefreshCannotHideANewerFailure();
        olderTokenRefreshCannotHideANewerSuccess();
        sharedTokenRefreshCountsForItsNewestCaller();
        tokenRefreshOutranksAnOlderBalance();
        failuresKeepTheSignIn();
        System.out.println("TakuSignInSyncTest: PASS");
    }

    private static void everySignInReturnsBeforeSlowServices() throws Exception {
        for (String method : List.of("password", "google", "email code")) {
            try (Fixture f = new Fixture()) {
                Gate activation = f.broker.nextActivation = new Gate();
                Gate balance = new Gate();
                f.accounts.balanceGates.put(ALICE, balance);
                JSONObject signedIn = promptly(method + " sign-in", () -> {
                    if (method.equals("password")) return f.manager.loginWithPassword(ALICE, "pw");
                    if (method.equals("google")) {
                        f.manager.startGoogleOAuth(null);
                        return f.manager.completeGoogleOAuthCallback("taku://auth/callback?code=c");
                    }
                    f.manager.loginWithEmailCode(ALICE, "123456");
                    while (!"signed_in".equals(f.manager.status().getString("authState"))) Thread.sleep(5);
                    return f.manager.status();
                });
                activation.awaitEntered("registration started: " + method);
                balance.awaitEntered("balance requested while the broker is held: " + method);
                check("signed_in".equals(signedIn.getString("authState")) && f.store.exists(), "signed in and saved: " + method);
                check(!signedIn.getBoolean("providerRegistered") && signedIn.isNull("creditsBalance"),
                        "what has not landed is not claimed: " + method);
                // The next task asks for the token, which must not wait for the broker either.
                check(!promptly("token", () -> f.manager.getValidAccessToken(false)).isEmpty(), "token served: " + method);
                // Polls while the broker is held add no extra registrations.
                for (int i = 0; i < 20; i++) promptly("status", f.manager::status);

                activation.release.countDown();
                balance.release.countDown();
                f.awaitPublished("both land in Settings: " + method, () -> f.registered() && f.credits() == ALICE_CREDITS);
                JSONObject status = f.manager.status();
                check(status.getBoolean("providerRegistered") && status.getDouble("creditsBalance") == ALICE_CREDITS,
                        "status agrees with Settings: " + method);
                check(f.broker.applied.stream().filter("activate"::equals).count() == 1, "registered once: " + f.broker.applied);
            }
        }
    }

    private static void balanceDoesNotWaitForTheBroker() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate activation = f.broker.nextActivation = new Gate();
            f.manager.loginWithPassword(ALICE, "pw");
            f.awaitPublished("balance lands first", () -> f.credits() == ALICE_CREDITS);
            check(!f.registered(), "the broker is still held");
            activation.release.countDown();
            f.awaitPublished("registration follows", f::registered);
            Gate next = f.broker.nextActivation = new Gate();
            check(!f.manager.loginWithPassword(BOB, "pw").getBoolean("providerRegistered"),
                    "a confirmed registration does not carry over to the next account");
            next.release.countDown();
            f.awaitPublished("next registration", f::registered);
        }
    }

    private static void signOutDiscardsWorkInFlight() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate activation = f.broker.nextActivation = new Gate();
            Gate balance = new Gate();
            f.accounts.balanceGates.put(ALICE, balance);
            f.manager.loginWithPassword(ALICE, "pw");
            activation.awaitEntered("registration in flight");
            balance.awaitEntered("balance in flight");
            Future<JSONObject> signOut = callers.submit(f.manager::logout);
            f.awaitPublished("signed out at once", f::signedOut);
            check(!f.store.exists(), "session removed while the broker is held");
            activation.release.countDown();
            balance.release.countDown();
            signOut.get(5, TimeUnit.SECONDS);
            check("deactivate".equals(f.broker.last()), "the sign-out has the last word: " + f.broker.applied);
            JSONObject status = f.manager.status();
            check("signed_out".equals(status.getString("authState")) && !status.getBoolean("providerRegistered")
                    && status.isNull("creditsBalance"), "nothing of the old session returns: " + status);
            f.signInAsBobAndFinish();
            check(!f.everShowedCredits(ALICE_CREDITS), "the late balance was dropped");
        }
    }

    private static void anotherAccountReplacesWorkInFlight() throws Exception {
        for (boolean signOutFirst : new boolean[] {true, false}) {
            try (Fixture f = new Fixture()) {
                Gate activation = f.broker.nextActivation = new Gate();
                Gate balance = new Gate();
                f.accounts.balanceGates.put(ALICE, balance);
                f.manager.loginWithPassword(ALICE, "pw");
                activation.awaitEntered("first registration in flight");
                balance.awaitEntered("first balance in flight");
                Future<JSONObject> signOut = null;
                if (signOutFirst) {
                    signOut = callers.submit(f.manager::logout);
                    f.awaitPublished("signed out", f::signedOut);
                }
                JSONObject second = promptly("second sign-in", () -> f.manager.loginWithPassword(BOB, "pw"));
                check(BOB.equals(second.getString("email")) && second.isNull("creditsBalance"), "second account starts clean");
                balance.release.countDown();
                f.awaitPublished("second balance", () -> f.credits() == BOB_CREDITS);
                check(!f.registered(), "the first account's registration does not count for the second");
                activation.release.countDown();
                if (signOut != null) signOut.get(5, TimeUnit.SECONDS);
                f.awaitPublished("second registration", f::registered);
                check("activate".equals(f.broker.last()) && f.broker.applied.stream().filter("activate"::equals).count() == 2,
                        "the broker is told again for the second account: " + f.broker.applied);
                JSONObject status = f.manager.status();
                check(BOB.equals(status.getString("email")) && status.getDouble("creditsBalance") == BOB_CREDITS
                        && !f.everShowedCredits(ALICE_CREDITS), "the first account's balance never shows: " + status);
            }
        }
    }

    /** An explicit refresh shares the guard: neither its balance nor its failure crosses accounts. */
    private static void refreshCannotCrossAccounts() throws Exception {
        for (boolean fails : new boolean[] {false, true}) {
            for (boolean replace : new boolean[] {false, true}) {
                try (Fixture f = new Fixture()) {
                    f.manager.loginWithPassword(ALICE, "pw");
                    f.awaitPublished("first balance", () -> f.registered() && f.credits() == ALICE_CREDITS);
                    Gate balance = new Gate();
                    f.accounts.balanceGates.put(ALICE, balance);
                    if (fails) f.accounts.balanceFailure = new TakuAccountClient.TransientAuthException("ERR_TRANSIENT_OFFLINE");
                    Future<JSONObject> refresh = callers.submit(f.manager::refreshAccount);
                    balance.awaitEntered("refresh in flight");
                    f.accounts.balanceFailure = null;
                    f.manager.logout();
                    if (replace) {
                        f.manager.loginWithPassword(BOB, "pw");
                        f.awaitPublished("second balance", () -> f.credits() == BOB_CREDITS);
                    }
                    balance.release.countDown();
                    try {
                        refresh.get(5, TimeUnit.SECONDS);
                        check(!fails, "a failed refresh is reported to its caller");
                    } catch (ExecutionException failure) {
                        check(fails && "ERR_TRANSIENT_OFFLINE".equals(failure.getCause().getMessage()), "refresh failure: " + failure);
                    }
                    JSONObject status = f.manager.status();
                    check(!status.getBoolean("transientOffline"), "a stale failure marks nobody offline");
                    check(replace ? status.getDouble("creditsBalance") == BOB_CREDITS : status.isNull("creditsBalance"),
                            "a stale refresh changes no balance: " + status);
                }
            }
        }
    }

    private static void newerBalanceWins() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate first = new Gate();
            f.accounts.balanceGates.put(ALICE, first);
            f.manager.loginWithPassword(ALICE, "pw");
            first.awaitEntered("sign-in balance in flight");
            f.accounts.aliceCredits = 5;
            check(f.manager.refreshAccount().getDouble("creditsBalance") == 5, "refresh answers first");
            first.release.countDown();
            f.signInAsBobAndFinish();
            check(!f.everShowedCredits(ALICE_CREDITS), "the older answer is dropped");
        }
    }

    /** A 401 to an old account's balance request must not refresh, mark or expire the next account. */
    private static void rejectedBalanceCannotRefreshAnotherAccount() throws Exception {
        for (IOException refreshFailure : List.of(
                new TakuAccountClient.TransientAuthException("ERR_TRANSIENT_OFFLINE"),
                new TakuAccountClient.PermanentAuthException("ERR_TOKEN_EXPIRED"))) {
            for (boolean signOutFirst : new boolean[] {true, false}) {
                try (Fixture f = new Fixture()) {
                    String scenario = refreshFailure.getMessage() + ", signed out first: " + signOutFirst;
                    f.manager.loginWithPassword(ALICE, "pw");
                    f.awaitPublished("first balance", () -> f.registered() && f.credits() == ALICE_CREDITS);
                    f.accounts.refreshFailure = refreshFailure;
                    Gate balance = new Gate();
                    f.accounts.balanceGates.put(ALICE, balance);
                    f.accounts.balanceFailure = new TakuAccountClient.UnauthorizedException("ERR_UNAUTHORIZED");
                    Future<JSONObject> refresh = callers.submit(f.manager::refreshAccount);
                    balance.awaitEntered("refresh in flight");
                    f.accounts.balanceFailure = null;
                    if (signOutFirst) f.manager.logout();
                    f.signInAsBobAndFinish();
                    int shownBefore = f.published.size();

                    balance.release.countDown();
                    check("ERR_SESSION_REPLACED".equals(failureCode(refresh)), "the old refresh ends: " + scenario);
                    JSONObject status = f.manager.status();
                    check("signed_in".equals(status.getString("authState")) && BOB.equals(status.getString("email"))
                            && f.store.exists(), "the new account stays signed in: " + scenario + " " + status);
                    check(status.getDouble("creditsBalance") == BOB_CREDITS && !status.getBoolean("transientOffline")
                            && status.getBoolean("providerRegistered"), "and unchanged: " + scenario + " " + status);
                    check(f.accounts.refreshes.isEmpty(), "no token was refreshed: " + f.accounts.refreshes);
                    check(f.published.size() == shownBefore, "Settings never showed a change: " + scenario);
                }
            }
        }
    }

    /** Whichever step of the newer refresh failed, an older answer does not bring the account back online. */
    private static void olderBalanceCannotHideANewerFailure() throws Exception {
        for (IOException balanceFailure : List.of(
                new TakuAccountClient.TransientAuthException("ERR_TRANSIENT_OFFLINE"),
                new TakuAccountClient.UnauthorizedException("ERR_UNAUTHORIZED"))) {
            for (boolean tokenRefreshes : new boolean[] {false, true}) {
                try (Fixture f = new Fixture()) {
                    String scenario = balanceFailure.getMessage() + ", token refreshes: " + tokenRefreshes;
                    if (tokenRefreshes) f.accounts.refreshFailure = null;
                    Gate first = new Gate();
                    f.accounts.balanceGates.put(ALICE, first);
                    f.manager.loginWithPassword(ALICE, "pw");
                    first.awaitEntered("sign-in balance in flight");
                    f.accounts.balanceFailure = balanceFailure;
                    check("ERR_TRANSIENT_OFFLINE".equals(failureCode(callers.submit(f.manager::refreshAccount))),
                            "the newer refresh fails: " + scenario);
                    check(f.manager.status().getBoolean("transientOffline"), "and marks the account offline: " + scenario);
                    f.accounts.balanceFailure = null;

                    first.release.countDown();
                    f.awaitSignInBalances();
                    JSONObject status = f.manager.status();
                    check(status.getBoolean("transientOffline") && status.isNull("creditsBalance"),
                            "the older answer is dropped: " + scenario + " " + status);
                    status = f.manager.refreshAccount();
                    check(!status.getBoolean("transientOffline") && status.getDouble("creditsBalance") == ALICE_CREDITS,
                            "the next refresh brings it back: " + scenario + " " + status);
                }
            }
        }
    }

    /** The older request's token refresh works, but the newer request has already found the account offline. */
    private static void olderTokenRefreshCannotHideANewerFailure() throws Exception {
        try (Fixture f = new Fixture()) {
            f.signInAsAliceAndFinish();
            f.accounts.refreshFailure = null;
            Gate older = new Gate();
            Future<JSONObject> first = f.startRejectedRefresh(older);
            f.accounts.balanceFailure = new TakuAccountClient.TransientAuthException("ERR_TRANSIENT_OFFLINE");
            check("ERR_TRANSIENT_OFFLINE".equals(failureCode(callers.submit(f.manager::refreshAccount))), "the newer refresh fails");
            check(f.manager.status().getBoolean("transientOffline"), "and marks the account offline");

            older.release.countDown();
            check("ERR_TRANSIENT_OFFLINE".equals(failureCode(first)), "the older retry fails too");
            check(f.accounts.refreshes.equals(List.of(ALICE)), "after one token refresh: " + f.accounts.refreshes);
            JSONObject status = f.manager.status();
            check(status.getBoolean("transientOffline"), "the account still shows offline: " + status);
            check("signed_in".equals(status.getString("authState"))
                    && FakeAccounts.refreshedToken(ALICE).equals(f.store.read().accessToken)
                    && FakeAccounts.refreshedToken(ALICE).equals(f.manager.getValidAccessToken(false)),
                    "the new token is kept all the same");

            f.accounts.balanceFailure = null;
            check(!f.manager.refreshAccount().getBoolean("transientOffline"), "the next refresh brings it back");
        }
    }

    /** The newer request gets its balance while the older one's token refresh is still failing. */
    private static void olderTokenRefreshCannotHideANewerSuccess() throws Exception {
        try (Fixture f = new Fixture()) {
            f.signInAsAliceAndFinish();
            Gate tokenRefresh = f.accounts.nextRefresh = new Gate();
            Gate older = new Gate();
            Future<JSONObject> first = f.startRejectedRefresh(older);
            older.release.countDown();
            tokenRefresh.awaitEntered("the older request refreshes the token");
            f.accounts.aliceCredits = 5;
            check(!f.manager.refreshAccount().getBoolean("transientOffline"), "the newer refresh succeeds");

            tokenRefresh.release.countDown();
            check("ERR_TRANSIENT_OFFLINE".equals(failureCode(first)), "the older one fails");
            JSONObject status = f.manager.status();
            check(!status.getBoolean("transientOffline") && status.getDouble("creditsBalance") == 5
                    && "signed_in".equals(status.getString("authState")), "the account still shows online: " + status);
        }
    }

    /** A token request that joins an older request's refresh gets the same answer, and it is the latest one. */
    private static void sharedTokenRefreshCountsForItsNewestCaller() throws Exception {
        try (Fixture f = new Fixture()) {
            f.signInAsAliceAndFinish();
            Gate tokenRefresh = f.accounts.nextRefresh = new Gate();
            Gate older = new Gate();
            Future<JSONObject> first = f.startRejectedRefresh(older);
            older.release.countDown();
            tokenRefresh.awaitEntered("the older request refreshes the token");
            f.manager.refreshAccount();
            CompletableFuture<Thread> joiner = new CompletableFuture<>();
            Future<String> newest = callers.submit(() -> {
                joiner.complete(Thread.currentThread());
                return f.manager.getValidAccessToken(true);
            });
            f.awaitPublished("the token request joins", () -> joiner.get().getState() == Thread.State.WAITING);

            tokenRefresh.release.countDown();
            check("ERR_TRANSIENT_OFFLINE".equals(failureCode(newest)) && "ERR_TRANSIENT_OFFLINE".equals(failureCode(first)),
                    "both callers learn of the failure");
            check(f.accounts.refreshes.size() == 1, "they shared one refresh: " + f.accounts.refreshes);
            check(f.manager.status().getBoolean("transientOffline"), "the newest caller's failure shows");
        }
    }

    /** A newer token refresh decides whether the account shows offline; the older balance still counts. */
    private static void tokenRefreshOutranksAnOlderBalance() throws Exception {
        for (boolean refreshFails : new boolean[] {true, false}) {
            try (Fixture f = new Fixture()) {
                Gate balance = new Gate();
                f.accounts.balanceGates.put(ALICE, balance);
                f.manager.loginWithPassword(ALICE, "pw");
                balance.awaitEntered("sign-in balance in flight");
                if (!refreshFails) f.accounts.refreshFailure = null;
                check(failureCode(callers.submit(() -> f.manager.getValidAccessToken(true)))
                        .equals(refreshFails ? "ERR_TRANSIENT_OFFLINE" : ""), "token refresh, fails: " + refreshFails);
                balance.release.countDown();
                f.awaitSignInBalances();
                JSONObject status = f.manager.status();
                check(status.getBoolean("transientOffline") == refreshFails, "the newer outcome shows: " + status);
                check(status.optDouble("creditsBalance", -1) == ALICE_CREDITS, "the balance is not lost: " + status);
            }
        }
    }

    private static void failuresKeepTheSignIn() throws Exception {
        try (Fixture f = new Fixture()) {
            f.broker.failure = new IOException("MAGPIE_NOT_READY");
            f.accounts.balanceCrash = new IllegalStateException("bad balance");
            check("signed_in".equals(f.manager.loginWithPassword(ALICE, "pw").getString("authState")), "signed in");
            f.awaitPublished("balance requested", () -> !f.accounts.balanceRequests.isEmpty());
            JSONObject status = f.manager.status();
            check("signed_in".equals(status.getString("authState")) && f.store.exists(), "background failures keep the session");
            check(!status.getBoolean("providerRegistered") && status.isNull("creditsBalance"), "and claim nothing");
            // Both workers survive: the broker is retried by an ordinary read, the balance by a refresh.
            f.broker.failure = null;
            f.accounts.balanceCrash = null;
            f.manager.status();
            f.awaitPublished("registration retried", f::registered);
            check(f.manager.refreshAccount().getDouble("creditsBalance") == ALICE_CREDITS, "balance fetched again");
            f.manager.logout();
            f.signInAsBobAndFinish();
        }
    }

    /** Runs [call] elsewhere: one that waits for a held service fails here instead of hanging. */
    private static <T> T promptly(String what, Callable<T> call) throws Exception {
        try {
            return callers.submit(call).get(3, TimeUnit.SECONDS);
        } catch (TimeoutException blocked) {
            throw new AssertionError(what + " waited for a slow service", blocked);
        }
    }

    private static String failureCode(Future<?> future) throws Exception {
        try {
            future.get(5, TimeUnit.SECONDS);
            return "";
        } catch (ExecutionException failure) {
            return failure.getCause().getMessage();
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
