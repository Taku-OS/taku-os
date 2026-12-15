package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

import static org.agentos.lab.ObservedActionTest.*;

/** Routes observed phone calls through the broker, using a host reply transport and display. */
public final class NativeBridgeObservedActionTest {
    private static final CodexAppServer server = new CodexAppServer();

    private static JSONObject tap() {
        return call("tap", options(new JSONObject().put("x",100).put("y",200)));
    }

    private static void request(int id, JSONObject call) throws Exception {
        NativeBridge.request(server, new JSONObject().put("id",id).put("method","item/tool/call").put("params",call));
    }

    private static Thread worker() {
        return NativeBridge.phoneWorkers.get(thread + "\n" + turn).iterator().next();
    }

    private static void join(Thread worker) throws InterruptedException {
        worker.join(4000);
        check(!worker.isAlive(), "phone worker finished before inspecting replies");
    }

    private static JSONObject approvedObservation() throws Exception {
        startTurn();
        NativeBridge.setPhonePermission(thread, "ask");
        JSONObject call = tap();
        int before = injections;
        request(1, call);
        JSONObject card = NativeBridge.requests.values().iterator().next();
        JSONObject bound = card.getJSONObject("params").getJSONObject("actionTarget");
        check(card.getString("method").equals("phone/action/requestApproval")
                && injections == before && !server.replies.containsKey(1), "request waits for approval");
        check(bound.similar(DedicatedScreensOnDevice.shared().actionTarget(thread, turn)),
                "approval carries the allocation, generation and revision at request time");
        call.getJSONObject("arguments").put("x",400);
        Thread worker;
        try (CleanupWork.Held held = NativeBridge.lock()) {
            NativeBridge.respond(card.getString("key"), new JSONObject().put("decision","accept"));
            worker = worker();
        }
        join(worker);
        JSONObject reply = server.replies.get(1);
        states(reply, "dispatched", "fresh_frame");
        check(reply.getBoolean("success") && body(reply).getString("callId").equals(call.getString("callId"))
                && injections == before + 1 && NativeBridge.requests.isEmpty(),
                "approval executes the frozen coordinates once and returns its observed frame");
        return call;
    }

    private static JSONObject suppressLateReplies() throws Exception {
        NativeBridge.setPhonePermission(thread, "full");
        int before = injections;
        Thread worker;
        stopAfterInput = true;
        try {
            try (CleanupWork.Held held = NativeBridge.lock()) {
                request(2, tap());
                worker = worker();
            }
            join(worker);
        } finally { stopAfterInput = false; }
        check(injections == before + 1 && !server.replies.containsKey(2),
                "turn sealed during capture receives no late result");

        startTurn();
        JSONObject call = tap();
        AtomicInteger attempts = new AtomicInteger();
        server.replyHook = (id, reply) -> {
            if (attempts.incrementAndGet() == 1) {
                NativeBridge.sealReviewInputs(call);
                throw new IOException("reply transport closed");
            }
        };
        try {
            try (CleanupWork.Held held = NativeBridge.lock()) {
                request(3, call);
                worker = worker();
            }
            join(worker);
        } finally { server.replyHook = null; }
        check(attempts.get() == 1 && !server.replies.containsKey(3),
                "an error during delivery cannot publish a fallback reply to the stopped turn");
        return call;
    }

    private static void cleanReceipts(JSONObject previous, JSONObject current) throws Exception {
        File root = new File(TaskBroker.ROOT, "tap-receipts");
        Path orphan = Files.createDirectories(root.toPath().resolve("orphan-turn")).resolve("old-marker");
        Files.createFile(orphan);
        check(PhoneActionObservation.attempted(root, previous), "completed call has a real on-disk marker");
        NativeBridge.event(new JSONObject().put("method","turn/completed").put("params",new JSONObject()
                .put("threadId",previous.getString("threadId")).put("turn",new JSONObject()
                        .put("id",previous.getString("turnId")).put("status","completed"))));
        try (var directories = Files.list(root.toPath())) {
            check(!PhoneActionObservation.attempted(root, previous) && PhoneActionObservation.attempted(root, current)
                    && directories.count() == 2 && Files.exists(orphan),
                    "completion deletes only its turn directory and leaves the other turn and orphan intact");
        }
        NativeBridge.closed();
        check(!root.exists() && NativeBridge.state.isEmpty(), "close removes all remaining receipt directories");
        int before = injections;
        request(4, current);
        states(server.replies.get(4), "rejected_before_input", "unavailable");
        check(!root.exists() && injections == before, "late request after close cannot recreate a marker or inject");
    }

    public static void main(String[] args) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("native-observation-").toFile();
        CodexAppServer.shared = server;
        try {
            JSONObject first = approvedObservation();
            JSONObject second = suppressLateReplies();
            cleanReceipts(first, second);
        } finally { SkillUninstall.deleteTree(TaskBroker.ROOT.toPath()); }
        System.out.println("NativeBridgeObservedActionTest: 3 cases, " + checks + " host checks passed");
    }
}
