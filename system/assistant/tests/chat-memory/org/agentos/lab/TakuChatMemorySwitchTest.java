package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Hold a provider call open across a switch notice. No sleeps, device or real messages. */
public final class TakuChatMemorySwitchTest {
    private static final String THREAD = "chat";
    private static int checks;

    private static void send(String id) {
        JSONObject task = new JSONObject().put("userWords", true).put("conversationId", THREAD)
                .put("prompt", "Sample message " + id);
        JSONObject p = new JSONObject().put("threadId", THREAD);
        TakuChatMemory.taskTurn(task, p);
        TakuChatMemory.event(new JSONObject().put("method", "turn/started")
                .put("params", p.put("turn", new JSONObject().put("id", id))));
    }

    // Wait for work already queued on the recorder, including the response handler.
    private static void drain() throws Exception {
        var field = TakuChatMemory.class.getDeclaredField("WORKER");
        field.setAccessible(true);
        ((ExecutorService) field.get(null)).submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    private static void expect(String label, String... ids) throws Exception {
        drain();
        if (MemoryBridge.timedOut) throw new AssertionError("switch blocked by provider");
        if (!MemoryBridge.sent.equals(List.of(ids))) {
            throw new AssertionError(label + ": expected " + List.of(ids) + ", got " + MemoryBridge.sent);
        }
        checks++;
        MemoryBridge.sent.clear();
    }

    private static void race(String result, boolean on, String... expected) throws Exception {
        TakuChatMemory.switched(true);
        MemoryBridge.hold(result);
        send("first");
        try {
            if (!MemoryBridge.entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("provider not called");
            if (!on) send("queued");
            TakuChatMemory.switched(on);
        } finally {
            MemoryBridge.release.countDown();
        }
        drain();
        send("next");
        expect(result + " after switch=" + on, expected);
    }

    public static void main(String[] args) throws Exception {
        race("off", true, "first", "next");
        race("error", true, "first", "next");
        race("stored", false, "first");
        TakuChatMemory.switched(true);
        send("reopened");
        expect("first message after reopening", "reopened");

        // A periodic "on" notice must not discard real messages already waiting in the worker queue.
        MemoryBridge.hold("stored");
        send("active");
        try {
            if (!MemoryBridge.entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("provider not called");
            send("queued");
            TakuChatMemory.switched(true);
        } finally {
            MemoryBridge.release.countDown();
        }
        expect("periodic on", "active", "queued");

        long[] now = {1_000_000};
        TakuChatMemory.clock = () -> now[0];
        MemoryBridge.result = "off";
        send("probe");
        drain();
        send("muted");
        JSONObject request=new JSONObject().put("threadId",THREAD).put("turnId","muted")
                .put("arguments",new JSONObject().put("text","Sample message muted"));
        MemoryChoice manual=new MemoryChoice(request,true);
        if(!manual.approved(1).getJSONObject("arguments").getString("turn").equals("muted"))throw new AssertionError("missing source while off");
        checks++;
        TakuChatMemory.event(new JSONObject().put("method","turn/completed").put("params",new JSONObject()
                .put("threadId",THREAD).put("turn",new JSONObject().put("id","muted"))));
        try { manual.approved(0); throw new AssertionError("completed source retained"); }
        catch(IOException expected){checks++;}
        expect("off with no newer notice", "probe");
        now[0] += TakuChatMemory.OFF_TRUST_MS + 1;
        send("retry");
        expect("probe after off expires", "retry");
        MemoryBridge.result = "error";
        send("unreachable");
        drain();
        send("paused");
        expect("back off on current failure", "unreachable");
        now[0] += TakuChatMemory.UNREACHABLE_MS + 1;
        send("recovered");
        expect("retry after failure", "recovered");
        TakuChatMemory.switched(true, 12);
        TakuChatMemory.switched(false, 11);
        send("current-on");
        expect("late off cannot mute a newer on", "current-on");
        TakuChatMemory.switched(false, 14);
        TakuChatMemory.switched(true, 13);
        send("current-off");
        expect("late on cannot undo a newer off");
        now[0] += TakuChatMemory.OFF_TRUST_MS - 1;
        TakuChatMemory.switched(false, 14);
        now[0] += 2;
        send("still-off");
        expect("same-generation maintenance refreshes off");
        TakuChatMemory.switched(true, 15);
        send("new-turn");
        expect("new generation reopens immediately", "new-turn");

        JSONObject params = new JSONObject().put("threadId", THREAD);
        JSONObject external = new JSONObject().put("conversationId", THREAD).put("prompt", "External submission");
        TakuChatMemory.taskTurn(external, params);
        TakuChatMemory.event(new JSONObject().put("method", "turn/started")
                .put("params", params.put("turn", new JSONObject().put("id", "unmarked"))));
        JSONObject steer = new JSONObject().put("threadId", THREAD).put("expectedTurnId", "new-turn")
                .put("input", new org.json.JSONArray().put(new JSONObject().put("type", "text").put("text", "External update")));
        TakuChatMemory.request("turn/steer", steer, false, java.util.concurrent.CompletableFuture.completedFuture(new JSONObject()));
        expect("no recording for unmarked tasks or external steers");
        TakuChatMemory.request("turn/steer", steer, true, java.util.concurrent.CompletableFuture.completedFuture(new JSONObject()));
        expect("the signed UI can steer its own recorded turn", "new-turn");
        System.out.println("TakuChatMemorySwitchTest: " + checks + " checks passed");
    }
}

final class MemoryBridge {
    static final List<String> sent = new ArrayList<>();
    static CountDownLatch entered, release;
    static String result;
    static boolean timedOut;

    static void hold(String response) {
        result = response;
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }

    static JSONObject provider(String method, JSONObject params) throws Exception {
        sent.add(params.getString("turn"));
        entered.countDown();
        if (!release.await(5, TimeUnit.SECONDS)) timedOut = true;
        String response = result;
        result = "stored";
        if ("error".equals(response)) throw new IOException("unreachable");
        return new JSONObject().put("reason", response);
    }
}

final class MemoryGen {
    static boolean owns(String thread) { return false; }
}

final class HarnessCatalog {
    static JSONObject replyContract() { throw new AssertionError("no assistant replies in this test"); }
}
