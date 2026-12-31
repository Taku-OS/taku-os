package org.agentos.lab;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;

/** A caller giving up against the broker's writer sending the same request, over the real stdio connection. */
public final class NativeCallDispatchTest {
    private static final String THREAD = "50000000-0000-4000-8000-000000000005";
    private static int checks;

    private interface Step { void run() throws Exception; }

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    /** The app-server: accepts everything and counts what it received. */
    private static void runtime() throws Exception {
        Map<String, Integer> received = new HashMap<>();
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                JSONObject request = new JSONObject(line);
                if (!request.has("id")) continue;
                String method = request.optString("method");
                JSONObject result = method.equals("test/received") ? new JSONObject(received) : new JSONObject().put("accepted", true);
                received.merge(method, 1, Integer::sum);
                System.out.println(new JSONObject().put("id", request.getInt("id")).put("result", result));
                System.out.flush();
            }
        }
    }

    private static int received(String method) throws Exception {
        return CodexAppServer.shared.call("test/received", new JSONObject()).optInt(method);
    }

    private static NativeBridge.Call queued(String method) throws Exception {
        NativeBridge.Call call = new NativeBridge.Call(method, new JSONObject().put("threadId", THREAD)
                .put("input", new JSONArray().put(new JSONObject().put("type", "text").put("text", ""))));
        check(NativeBridge.enqueue(call), "The request is queued");
        return call;
    }

    private static void timesOut(NativeBridge.Call call) throws Exception {
        try { NativeBridge.await(call, 1, TimeUnit.MILLISECONDS); }
        catch (TimeoutException expected) { checks++; return; }
        throw new AssertionError("Nothing answered this call");
    }

    private static void reaches(CountDownLatch barrier) throws Exception {
        if (!barrier.await(10, TimeUnit.SECONDS)) throw new AssertionError("The writer never got there");
    }

    /** Runs the broker's own dispatch on a writer thread, and [meanwhile] here while it is under way. */
    private static void whileDispatching(Step meanwhile) throws Exception {
        Throwable[] failure = new Throwable[1];
        Thread writer = new Thread(() -> {
            try { NativeBridge.tick(); } catch (Throwable error) { failure[0] = error; }
        }, WRITER);
        writer.setDaemon(true);
        writer.start();
        meanwhile.run();
        writer.join(10_000);
        check(!writer.isAlive() && failure[0] == null, "The writer finished: " + failure[0]);
    }

    private static final String WRITER = "dispatch-writer";

    private static void writerBlocksRegistering() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet())
                if (thread.getKey().getName().equals(WRITER) && thread.getKey().getState() == Thread.State.BLOCKED
                        && Arrays.stream(thread.getValue()).anyMatch(frame -> frame.getMethodName().equals("beforeSend"))) return;
            Thread.sleep(5);
        }
        throw new AssertionError("The writer never reached registration");
    }

    /** The writer has resolved the parameters; the caller times out before the writer claims the request. */
    private static void aTimeoutBeforeTheClaimSendsNothing() throws Exception {
        CountDownLatch resolved = new CountDownLatch(1), resume = new CountDownLatch(1);
        MemoryGen.owned = THREAD;
        try {
            NativeBridge.Call call = queued("turn/start");
            call.invitationInput = () -> {
                resolved.countDown();
                reaches(resume);
                return "resolved";
            };
            whileDispatching(() -> {
                reaches(resolved);
                timesOut(call);
                resume.countDown();
            });
            check(call.result.isCancelled() && !call.nativeSent, "The caller won: the request is cancelled, not sent");
            check(!NativeBridge.calls.containsValue(call), "A cancelled request leaves no registration");
            check(!NativeBridge.admissions.active(), "Nor does it hold the runtime");
            check(received("turn/start") == 0, "The runtime never sees it");
        } finally {
            MemoryGen.owned = "";
        }
        NativeBridge.Call retry = queued("turn/start");
        NativeBridge.tick();
        check(received("turn/start") == 1 && retry.result.get().getBoolean("accepted"), "The retry is the only one that runs");
        NativeBridge.admissions.turnStarted(THREAD);
    }

    /** The writer has claimed the request and is about to register it; only then does the caller time out. */
    private static void aTimeoutAfterTheClaimKeepsTheResult() throws Exception {
        CountDownLatch prepared = new CountDownLatch(1), resume = new CountDownLatch(1);
        NativeBridge.Call call = queued("turn/steer");
        call.workspaceGuard = () -> {
            prepared.countDown();
            reaches(resume);
        };
        whileDispatching(() -> {
            reaches(prepared);
            synchronized (NativeBridge.admissions) {
                resume.countDown();
                writerBlocksRegistering();
                timesOut(call);
                check(!call.result.isDone(), "The writer won: the caller can no longer cancel the request");
            }
        });
        check(received("turn/steer") == 1, "It is sent once");
        check(call.result.get(0, TimeUnit.SECONDS).getBoolean("accepted"), "What follows from the request still gets its result");
        check(!NativeBridge.calls.containsValue(call) && !NativeBridge.admissions.active(), "The answer settles it");
    }

    private static void onlyOneSideWins() throws Exception {
        for (int i = 0; i < 500; i++) {
            NativeBridge.Call call = new NativeBridge.Call("turn/steer", new JSONObject());
            CyclicBarrier start = new CyclicBarrier(2);
            Thread caller = new Thread(() -> {
                try { start.await(); } catch (Exception broken) { throw new AssertionError(broken); }
                call.giveUp();
            });
            caller.start();
            start.await();
            boolean claimed = true;
            try { call.claimDispatch(); } catch (CancellationException lost) { claimed = false; }
            caller.join();
            if (claimed == call.result.isCancelled()) throw new AssertionError("Both or neither won in round " + i);
        }
        checks++;
    }

    /** MemoryGen queues its ephemeral thread/start directly; this fixture's createAcpThread() throws. */
    private static void anEphemeralStartOpensNoConversationOnAnotherRuntime() throws Exception {
        NativeBridge.Call call = new NativeBridge.Call("thread/start", new JSONObject().put("ephemeral", true));
        RuntimeManager.activeCodex = false;
        try {
            check(NativeBridge.inbox.offer(call), "The organizer's request is queued");
            NativeBridge.tick();
        } finally {
            RuntimeManager.activeCodex = true;
        }
        try {
            call.result.get(0, TimeUnit.SECONDS);
            throw new AssertionError("An ephemeral run cannot start while another runtime is selected");
        } catch (ExecutionException expected) {
            check("RUNTIME_CHANGED".equals(expected.getCause().getMessage()), "The caller learns why: " + expected.getCause());
        }
        check(received("thread/start") == 0, "Codex never sees it");
    }

    private static void aFailedWriteLeavesNoRegistration() throws Exception {
        CodexAppServer.shared.close();
        NativeBridge.Call call = queued("turn/steer");
        NativeBridge.tick();
        try {
            call.result.get(0, TimeUnit.SECONDS);
            throw new AssertionError("A closed connection cannot take a request");
        } catch (ExecutionException expected) {
            check(expected.getCause() instanceof IOException, "The caller learns why: " + expected.getCause());
        }
        check(!NativeBridge.calls.containsValue(call), "The failed request is unregistered");
        check(call.nativeSent, "But it is not reported as certainly undelivered");
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("runtime")) { runtime(); return; }
        ModelConnection.runtime = NativeCallDispatchTest.class.getName();
        CodexAppServer.shared();
        try {
            aTimeoutBeforeTheClaimSendsNothing();
            aTimeoutAfterTheClaimKeepsTheResult();
            onlyOneSideWins();
            anEphemeralStartOpensNoConversationOnAnotherRuntime();
            aFailedWriteLeavesNoRegistration();
        } finally {
            CodexAppServer.shared.close();
            CodexAppServer.shared = null;
        }
        System.out.println("NativeCallDispatchTest passed " + checks + " checks");
    }
}
