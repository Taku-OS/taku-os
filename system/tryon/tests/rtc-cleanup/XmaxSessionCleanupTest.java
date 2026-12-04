// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

public final class XmaxSessionCleanupTest {
    private static final String ACCOUNT = "fixture-permanent-key";
    private static final String TEMPORARY = "fixture-temporary-key";
    private static final String SESSION = "/session/fixture-session";
    private static final String KEY = "/temporary-api-key/" + TEMPORARY;

    public static void main(String[] args) throws Exception {
        preservesUnfinishedSteps();
        closesWithAccountCredentialAfterTemporaryExpiry();
        acceptsProviderEvidenceForLostReplies();
        preservesAdmissionOnUnconfirmedCleanup();
        publishesRecoveryAfterTermination();
        distinguishesHttpNotFoundFromProviderAbsence();
        retriesTransportAfterExhaustingAutomaticAttempts();
        recoversAutomaticallyWithCappedBackoff();
        System.out.println("XmaxSessionCleanupTest passed");
    }

    private static void preservesUnfinishedSteps() throws Exception {
        Cloud cloud = new Cloud();
        XmaxSessionClient client = open(cloud);
        cloud.expect("DELETE", SESSION, TEMPORARY, null);
        check(!client.close(), "a network failure leaves the session unconfirmed");
        cloud.done();

        cloud.expect("DELETE", SESSION, TEMPORARY, success("CLOSED"));
        cloud.expect("PUT", KEY + "/inactive", ACCOUNT, null);
        cloud.expect("GET", KEY + "/status", ACCOUNT, success("active"));
        check(!client.close(), "a key that remains active leaves cleanup unconfirmed");
        cloud.done();

        cloud.expect("PUT", KEY + "/inactive", ACCOUNT, success("inactive"));
        check(client.close(), "retry resumes at the remaining key revocation");
        check(client.close(), "a completed cleanup makes no further requests");
        cloud.done();
    }

    private static void closesWithAccountCredentialAfterTemporaryExpiry() throws Exception {
        Cloud cloud = new Cloud();
        XmaxSessionClient client = open(cloud);
        cloud.expect("DELETE", SESSION, TEMPORARY, rejected(46018));
        cloud.expect("DELETE", SESSION, ACCOUNT, success("TIMEOUT"));
        cloud.expect("PUT", KEY + "/inactive", ACCOUNT, success(null));
        check(client.close(), "an expired temporary key does not block closing the session");
        cloud.done();
    }

    private static void acceptsProviderEvidenceForLostReplies() throws Exception {
        Cloud cloud = new Cloud();
        XmaxSessionClient client = open(cloud);
        cloud.expect("DELETE", SESSION, TEMPORARY, rejected(46012));
        cloud.expect("PUT", KEY + "/inactive", ACCOUNT, null);
        cloud.expect("GET", KEY + "/status", ACCOUNT, success("timeout"));
        check(client.close(), "a nonexistent session and confirmed key expiry complete cleanup");
        cloud.done();
    }

    private static void preservesAdmissionOnUnconfirmedCleanup() throws Exception {
        Cloud cloud = new Cloud();
        XmaxSessionClient client = open(cloud);
        AttemptOwner<XmaxSessionClient> owner = new AttemptOwner<>(XmaxSessionClient::cancel);
        owner.start(client, () -> {});
        owner.close();
        cloud.expect("DELETE", SESSION, TEMPORARY, rejected(46013));
        owner.cloudClosed(client.close());
        check(!owner.closed(), "ownership rejection does not prove the session closed");
        cloud.done();

        cloud.expect("DELETE", SESSION, TEMPORARY, success("CLOSED"));
        cloud.expect("PUT", KEY + "/inactive", ACCOUNT, success(null));
        owner.retryCleanup(session -> owner.cloudClosed(session.close()));
        check(owner.closed(), "explicit retry can release the same owner");
        owner.retryCleanup(session -> { throw new AssertionError("closed owner retried"); });
        cloud.done();
    }

    private static void publishesRecoveryAfterTermination() throws Exception {
        CallTryOnDiagnosticRecorder report = new CallTryOnDiagnosticRecorder(
                null, "preview", "stopped", () -> 0, () -> 0, (attempt, store, snapshot) -> {});
        report.finish("stopped", "stopped", "user_stop", 0, 0, 0);
        report.cloudCleanup(false);
        check(!report.snapshot().getBoolean("cloudCleanupConfirmed"), "reports exhausted cleanup");
        report.cloudCleanup(true);
        check(report.snapshot().getBoolean("cloudCleanupConfirmed"), "later confirmation updates diagnostics");
    }

    private static void distinguishesHttpNotFoundFromProviderAbsence() throws Exception {
        XmaxSessionClient.Failure missing = XmaxSessionClient.Network.cleanupRejection(404, rejected(46012));
        check(missing.providerApiCode == 46012 && missing.providerHttpStatus == 404,
                "a typed provider refusal can confirm absence on HTTP 404");
        XmaxSessionClient.Failure path = XmaxSessionClient.Network.cleanupRejection(404, "");
        check(path.providerApiCode == 0 && path.providerHttpStatus == 404,
                "a bare HTTP 404 supplies no session evidence");
    }

    private static void retriesTransportAfterExhaustingAutomaticAttempts() throws Exception {
        Cloud cloud = new Cloud();
        XmaxSessionClient client = open(cloud);
        for (int attempt = 0; attempt < 3; attempt++) cloud.expect("DELETE", SESSION, TEMPORARY, null);
        BlockingQueue<Boolean> results = new LinkedBlockingQueue<>();
        ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
        try {
            XmaxCallTransport transport = new XmaxCallTransport(new Context(), cleanupListener(results), client, worker);
            transport.stop();
            check(Boolean.FALSE.equals(results.poll(10, TimeUnit.SECONDS)),
                    "transport reports unconfirmed cleanup after its automatic retries");
            cloud.done();
            cloud.expect("DELETE", SESSION, TEMPORARY, success("CLOSED"));
            cloud.expect("PUT", KEY + "/inactive", ACCOUNT, success(null));
            transport.retryCleanup();
            transport.retryCleanup();
            check(Boolean.TRUE.equals(results.poll(10, TimeUnit.SECONDS)),
                    "explicit retry confirms the same session on the existing worker");
            check(worker.awaitTermination(10, TimeUnit.SECONDS), "successful cleanup terminates its worker");
            check(results.isEmpty(), "repeated retry requests create no extra completion");
            cloud.done();
        } finally {
            worker.shutdownNow();
        }
    }

    private static void recoversAutomaticallyWithCappedBackoff() throws Exception {
        Cloud cloud = new Cloud();
        XmaxSessionClient client = open(cloud);
        for (int attempt = 0; attempt < 8; attempt++) cloud.expect("DELETE", SESSION, TEMPORARY, null);
        cloud.expect("DELETE", SESSION, TEMPORARY, success("CLOSED"));
        cloud.expect("PUT", KEY + "/inactive", ACCOUNT, success(null));
        BlockingQueue<Boolean> results = new LinkedBlockingQueue<>();
        List<Long> delays = new ArrayList<>();
        ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1) {
            @Override public ScheduledFuture<?> schedule(Runnable action, long delay, TimeUnit unit) {
                if (delay > 0) delays.add(unit.toSeconds(delay));
                return super.schedule(action, 0, TimeUnit.SECONDS);
            }
        };
        try {
            XmaxCallTransport transport = new XmaxCallTransport(new Context(), cleanupListener(results), client, worker);
            transport.stop();
            check(Boolean.FALSE.equals(results.poll(10, TimeUnit.SECONDS)), "offline cleanup remains pending");
            check(Boolean.TRUE.equals(results.poll(10, TimeUnit.SECONDS)),
                    "cleanup confirms automatically when the provider becomes reachable");
            check(worker.awaitTermination(10, TimeUnit.SECONDS), "confirmed cleanup terminates its worker");
            check(delays.equals(List.of(1L, 1L, 30L, 60L, 120L, 240L, 300L, 300L)),
                    "cleanup backoff grows to a five-minute cap");
            check(results.isEmpty(), "pending and confirmed cleanup are each reported once");
            cloud.done();
        } finally {
            worker.shutdownNow();
        }
    }

    private static CallTryOnRtc.Listener cleanupListener(BlockingQueue<Boolean> results) {
        return new CallTryOnRtc.Listener() {
            @Override public void onState(String state) {}
            @Override public void onRemoteFrame(byte[] jpeg, int width, int height) {}
            @Override public void onFailure(String code) {}
            @Override public void onCleanup(boolean confirmed) { results.add(confirmed); }
        };
    }

    private static XmaxSessionClient open(Cloud cloud) throws Exception {
        cloud.expect("POST", "/temporary-api-key", ACCOUNT,
                new JSONObject().put("success", true)
                        .put("data", new JSONObject().put("temporaryApiKey", TEMPORARY)).toString());
        cloud.expect("POST", "/session", TEMPORARY,
                new JSONObject().put("success", true).put("data", new JSONObject()
                        .put("sessionUid", "fixture-session")
                        .put("modelExtra", XmaxSessionClient.object(
                                "room_id", "fixture-room", "rtc_user_id", "fixture-user",
                                "room_token", "fixture-room-token", "rtc_bot_id", "fixture-bot",
                                "rtc_app_id", XmaxSessionClient.APP_ID))).toString());
        XmaxSessionClient client = new XmaxSessionClient("global", cloud);
        client.open(ACCOUNT);
        cloud.done();
        return client;
    }

    private static String success(String status) throws Exception {
        JSONObject data = new JSONObject();
        if (status != null) data.put("status", status);
        return new JSONObject().put("success", true).put("data", data).toString();
    }

    private static String rejected(int code) throws Exception {
        return new JSONObject().put("success", false).put("code", code).toString();
    }

    private static final class Cloud implements XmaxSessionClient.Http {
        private record Request(String method, String path, String key, String response) {}
        private final Deque<Request> requests = new ArrayDeque<>();

        void expect(String method, String path, String key, String response) {
            requests.addLast(new Request(method, path, key, response));
        }
        void done() { check(requests.isEmpty(), "expected requests finished"); }

        @Override public JSONObject json(String method, String url, String key, JSONObject body, boolean cleanup)
                throws XmaxSessionClient.Failure {
            Request expected = requests.pollFirst();
            check(expected != null && method.equals(expected.method()) && url.endsWith(expected.path())
                    && key.equals(expected.key()), "unexpected provider request order");
            check(cleanup != "POST".equals(method), "only cleanup requests run after cancellation");
            if (expected.response() == null)
                throw new XmaxSessionClient.Failure("model_reported_error", "cleanup", "network_failure", 0);
            return XmaxSessionClient.Network.envelope(expected.response(), cleanup);
        }
        @Override public void upload(String url, Map<String, String> headers, byte[] bytes) {
            throw new AssertionError("cleanup cannot upload a reference");
        }
        @Override public void cancel() {}
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
