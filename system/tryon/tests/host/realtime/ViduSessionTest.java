// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Exercises the actual Vidu state machine with a fake HTTP and WebSocket boundary. */
public final class ViduSessionTest {
    private static final String JPEG = "data:image/jpeg;base64,/9j/2Q==";
    private static final String KEY = "vda_test-token";

    public static void main(String[] args) throws Exception {
        retriesNotReadyAndWaitsForExplicitEnd();
        closesAfterAnInitRacingWithCancellation();
        cancellationDuringCreateNeverStartsBilling();
        rejectsMalformedReferenceLocally();
        System.out.println("Vidu managed session protocol and cleanup passed");
    }

    private static void retriesNotReadyAndWaitsForExplicitEnd() throws Exception {
        FakeWire wire = new FakeWire();
        Observations observed = new Observations();
        ViduSessionClient client = new ViduSessionClient(wire, observed);
        client.start(KEY, JPEG, ViduSessionClient.TRY_ON);
        JSONObject first = take(wire.outgoing);
        equal(1, first.getInt("type"));
        equal(1, first.getInt("seq_id"));
        equal(1, first.getJSONObject("payload").getJSONObject("conn_init").getInt("version"));
        wire.ack(first, false, "NOT_READY");
        JSONObject retry = take(wire.outgoing);
        equal(3, retry.getInt("seq_id"));
        wire.ack(first, true, ""); // A stale ACK cannot start media for the retry.
        equal(null, observed.ready.poll(80, TimeUnit.MILLISECONDS));
        wire.ack(retry, true, "");
        ViduSessionClient.Session session = take(observed.ready);
        equal("19", session.userId);
        equal("31", session.renderUid);
        equal(175, session.maxDurationSeconds);
        equal(ViduSessionClient.TRY_ON, wire.mode);

        client.close();
        client.close();
        JSONObject hangup = take(wire.outgoing);
        equal(5, hangup.getInt("type"));
        equal("user_hangup", hangup.getJSONObject("payload").getJSONObject("hangup").getString("hangup_reason"));
        equal(true, take(observed.cleanup));
        equal(2, wire.queries);
        equal(1, wire.closes);
        equal(null, observed.failure.poll());
    }

    private static void closesAfterAnInitRacingWithCancellation() throws Exception {
        FakeWire wire = new FakeWire();
        Observations observed = new Observations();
        wire.endAfter = 4; // Never report ended within the client's three verification attempts.
        ViduSessionClient client = new ViduSessionClient(wire, observed);
        client.start("test-token", JPEG, ViduSessionClient.REPLACE_SUBJECT);
        JSONObject init = take(wire.outgoing);
        client.close();
        equal(5, take(wire.outgoing).getInt("type"));
        wire.ack(init, true, ""); // This must not start RTC or produce a successful cleanup callback.
        equal(false, take(observed.cleanup));
        equal(null, observed.ready.poll());
        equal(null, observed.failure.poll());
        equal(ViduSessionClient.REPLACE_SUBJECT, wire.mode);
    }

    private static void cancellationDuringCreateNeverStartsBilling() throws Exception {
        FakeWire wire = new FakeWire();
        Observations observed = new Observations();
        wire.allowCreate = new CountDownLatch(1);
        ViduSessionClient client = new ViduSessionClient(wire, observed);
        client.start(KEY, JPEG, ViduSessionClient.TRY_ON);
        equal(true, wire.creating.await(4, TimeUnit.SECONDS));
        client.close();
        wire.allowCreate.countDown();
        equal(true, take(observed.cleanup));
        equal(null, wire.events);
        equal(0, wire.queries);
    }

    private static void rejectsMalformedReferenceLocally() throws Exception {
        FakeWire wire = new FakeWire();
        Observations observed = new Observations();
        ViduSessionClient client = new ViduSessionClient(wire, observed);
        client.start(KEY, "https://example.invalid/garment.jpg", ViduSessionClient.TRY_ON);
        equal("invalid_reference", take(observed.failure));
        equal(true, take(observed.cleanup));
        equal(1L, wire.creating.getCount());
    }

    private static final class Observations implements ViduSessionClient.Listener {
        final BlockingQueue<ViduSessionClient.Session> ready = new LinkedBlockingQueue<>();
        final BlockingQueue<String> failure = new LinkedBlockingQueue<>();
        final BlockingQueue<Boolean> cleanup = new LinkedBlockingQueue<>();
        @Override public void onReady(ViduSessionClient.Session session) { ready.add(session); }
        @Override public void onFailure(String code) { failure.add(code); }
        @Override public void onCleanup(boolean confirmed) { cleanup.add(confirmed); }
    }

    private static final class FakeWire implements ViduSessionClient.Wire {
        final BlockingQueue<JSONObject> outgoing = new LinkedBlockingQueue<>();
        final CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch allowCreate = new CountDownLatch(0);
        ViduSessionClient.SocketEvents events;
        String mode;
        int endAfter = 2;
        int closes, queries;

        @Override public ViduSessionClient.Session create(String authorization, String image, String editingType)
                throws ViduSessionClient.Failure {
            equal(KEY, authorization);
            equal(JPEG, image);
            mode = editingType;
            creating.countDown();
            try { equal(true, allowCreate.await(4, TimeUnit.SECONDS)); }
            catch (InterruptedException error) { throw new AssertionError(error); }
            return new ViduSessionClient.Session(parse("""
                    {"live":{"id":"123","live_duration":175},
                     "rtc":{"app_id":"the-app","channel_id":"room","token":"rtc-token","user_id":"19","provider":"agora"},
                     "render_uid":"31"}
                    """));
        }

        @Override public ViduSessionClient.Socket socket(String authorization, String liveId, String connectionId,
                ViduSessionClient.SocketEvents events) {
            equal(KEY, authorization);
            equal("123", liveId);
            this.events = events;
            return new ViduSessionClient.Socket() {
                @Override public void connect() { events.opened(); }
                @Override public void send(String text) { outgoing.add(parse(text)); }
                @Override public boolean isOpen() { return true; }
                @Override public void close() { closes++; events.disconnected("websocket_closed"); }
            };
        }

        @Override public boolean ended(String authorization, String liveId) {
            equal(KEY, authorization);
            equal("123", liveId);
            return ++queries >= endAfter;
        }

        void ack(JSONObject init, boolean success, String reason) throws Exception {
            events.message(new JSONObject().put("type", 2).put("seq_id", init.getInt("seq_id") + 1)
                    .put("live_id", init.getString("live_id")).put("conn_id", init.getString("conn_id"))
                    .put("payload", new JSONObject().put("conn_init_ack", new JSONObject().put("success", success)
                            .put("error_code", reason))).toString());
        }
    }

    private static JSONObject parse(String json) {
        try { return new JSONObject(json); }
        catch (org.json.JSONException invalid) { throw new AssertionError(invalid); }
    }

    private static <T> T take(BlockingQueue<T> queue) throws InterruptedException {
        T value = queue.poll(4, TimeUnit.SECONDS);
        if (value == null) throw new AssertionError("Timed out waiting for Vidu control");
        return value;
    }

    private static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError("Expected " + expected + ", received " + actual);
    }
}
