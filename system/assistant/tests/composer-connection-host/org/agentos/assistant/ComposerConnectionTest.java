package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ComposerConnectionTest {
    private static final String THREAD = "01a22265-3e17-7e91-83a6-b5e7662ded3f";
    private static final class TestContext extends Context {
        final MemoryPreferences prefs = new MemoryPreferences();
        public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }
    private static ComposerOptions.Catalog catalog() throws Exception {
        return new ComposerOptions.Catalog(new JSONArray().put(new JSONObject().put("model", "old-model"))
                .put(new JSONObject().put("model", "group/current")));
    }
    private static JSONObject selected(String mode) throws Exception {
        return new JSONObject().put("mode", mode).put("model", "magpie".equals(mode) ? "group/current" : "");
    }
    private static void await(CountDownLatch latch) throws Exception {
        if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("test barrier timed out");
    }
    private static void join(Thread thread) throws Exception {
        thread.join(5000);
        if (thread.isAlive()) throw new AssertionError("connection/send deadlock");
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private interface Step { Object run() throws Throwable; }
    /** Runs [step] on its own thread; it must finish at once, never wait for the switch's RPC. Returns its failure. */
    private static Throwable promptly(String what, Step step) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try { step.run(); } catch (Throwable error) { failure.set(error); }
        });
        thread.start();
        thread.join(2000);
        if (thread.isAlive()) throw new AssertionError(what + " waited for the Broker connection RPC");
        return failure.get();
    }
    private static void switchWindow(boolean loseReply) throws Exception {
        TestContext context = new TestContext();
        context.prefs.edit().putString("modelConnectionMode", "openai").putString("model", "old-model").commit();
        ComposerOptions.SubmissionOptions old = new ComposerOptions.SubmissionOptions(catalog(), null);
        CountDownLatch remoteChanged = new CountDownLatch(1), releaseReply = new CountDownLatch(1);
        AtomicReference<Throwable> switchResult = new AtomicReference<>();
        NativeClient.transport = request -> {
            remoteChanged.countDown(); // Broker has changed mode; its response is still in flight.
            await(releaseReply);
            if (loseReply) throw new IOException("lost select reply");
            return selected("magpie");
        };
        JSONObject untouched = new JSONObject().put("marker", true);
        Thread switching = new Thread(() -> {
            try { ComposerOptions.switchConnection(context, "magpie", "group/current"); }
            catch (Throwable error) { switchResult.set(error); }
        });
        switching.start();
        try {
            await(remoteChanged);
            // The draft stays readable while the Broker answers the switch.
            check(promptly("composer/read", () -> ComposerState.read(context.prefs, THREAD)) == null, "draft read failed during the switch");
            // Real composer reservation already owns this monitor when invoking apply: it is refused, not held.
            Throwable stale = promptly("an old send", () -> {
                synchronized (ComposerPreferences.class) { old.apply(context.prefs, THREAD, untouched); }
                return null;
            });
            check(stale instanceof ComposerOptions.ConnectionChanged, "old send used old preferences while broker select was in flight");
            Throwable during = promptly("a send prepared mid-switch",
                    () -> { new ComposerOptions.SubmissionOptions(catalog(), null).apply(context.prefs, THREAD, new JSONObject()); return null; });
            check(during instanceof ComposerOptions.ConnectionChanged, "a send applied during the switch was accepted");
        } finally {
            releaseReply.countDown();
            join(switching);
        }
        check(loseReply ? switchResult.get() instanceof IOException : switchResult.get() == null, "unexpected switch result");
        check(untouched.length() == 1, "rejected send modified its request");
        if (loseReply) {
            ComposerOptions.SubmissionOptions uncertain = new ComposerOptions.SubmissionOptions(catalog(), null);
            try {
                uncertain.apply(context.prefs, THREAD, new JSONObject());
                throw new AssertionError("uncertain connection accepted a send");
            } catch (ComposerOptions.ConnectionChanged expected) { }
            NativeClient.transport = request -> { throw new IOException("read unavailable"); };
            try {
                ComposerOptions.prepareSubmission(context);
                throw new AssertionError("failed reconciliation accepted a send");
            } catch (IOException expected) { }
            try {
                new ComposerOptions.SubmissionOptions(catalog(), null).apply(context.prefs, THREAD, new JSONObject());
                throw new AssertionError("a failed reconciliation cleared the uncertain connection");
            } catch (ComposerOptions.ConnectionChanged expected) { }
            // While the next reconciliation reads the Broker, drafts stay readable and sends stay refused.
            CountDownLatch reading = new CountDownLatch(1), releaseRead = new CountDownLatch(1);
            NativeClient.transport = request -> {
                if ("rpc".equals(request.optString("op"))) return new JSONObject().put("data", catalog().getModels());
                reading.countDown();
                await(releaseRead);
                return selected("magpie");
            };
            AtomicReference<ComposerOptions.SubmissionOptions> reconciled = new AtomicReference<>();
            AtomicReference<Throwable> reconcileResult = new AtomicReference<>();
            Thread reconciling = new Thread(() -> {
                try { reconciled.set(ComposerOptions.prepareSubmission(context)); } catch (Throwable error) { reconcileResult.set(error); }
            });
            reconciling.start();
            try {
                await(reading);
                check(promptly("composer/read", () -> ComposerState.read(context.prefs, THREAD)) == null, "draft read failed during reconciliation");
                check(promptly("a send during reconciliation",
                        () -> { new ComposerOptions.SubmissionOptions(catalog(), null).apply(context.prefs, THREAD, new JSONObject()); return null; })
                        instanceof ComposerOptions.ConnectionChanged, "a send was accepted before the connection was settled");
            } finally {
                releaseRead.countDown();
                join(reconciling);
            }
            check(reconcileResult.get() == null && reconciled.get() != null, "reconciliation failed");
        }
        NativeClient.transport = request -> "rpc".equals(request.optString("op"))
                ? new JSONObject().put("data", catalog().getModels()) : selected("magpie");
        JSONObject fresh = new JSONObject();
        ComposerOptions.prepareSubmission(context).apply(context.prefs, THREAD, fresh);
        check("group/current".equals(fresh.getString("model")), "fresh send did not use new connection");
        check("magpie".equals(context.prefs.getString("modelConnectionMode", "")), "preferences not reconciled");
    }
    /** A plain read that finds the connection unchanged keeps sends prepared before it (and the catalog cache) valid. */
    private static void plainReadKeepsPreparedSend() throws Exception {
        TestContext context = new TestContext();
        context.prefs.edit().putString("modelConnectionMode", "magpie").putString("model", "group/current").commit();
        NativeClient.transport = request -> "rpc".equals(request.optString("op"))
                ? new JSONObject().put("data", catalog().getModels()) : selected("magpie");
        ComposerOptions.SubmissionOptions prepared = ComposerOptions.prepareSubmission(context);
        long generation = ComposerOptions.INSTANCE.getConnectionGeneration();
        ComposerOptions.readConnection(context);
        check(generation == ComposerOptions.INSTANCE.getConnectionGeneration(), "an unchanged read advanced the connection generation");
        JSONObject request = new JSONObject();
        prepared.apply(context.prefs, THREAD, request);
        check("group/current".equals(request.getString("model")), "a send prepared before an unchanged read was refused");
    }
    private static void sendBeforeSwitch() throws Exception {
        TestContext context = new TestContext();
        context.prefs.edit().putString("modelConnectionMode", "openai").putString("model", "old-model").commit();
        ComposerOptions.SubmissionOptions options = new ComposerOptions.SubmissionOptions(catalog(), null);
        CountDownLatch reserved = new CountDownLatch(1), finishReservation = new CountDownLatch(1);
        CountDownLatch switchingStarted = new CountDownLatch(1), remoteCalled = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        JSONObject request = new JSONObject();
        NativeClient.transport = input -> { remoteCalled.countDown(); return selected("magpie"); };
        Thread sending = new Thread(() -> {
            try {
                synchronized (ComposerPreferences.class) {
                    options.apply(context.prefs, THREAD, request);
                    reserved.countDown();
                    await(finishReservation); // reservation persists before releasing this lock
                }
            } catch (Throwable error) { failure.set(error); }
        });
        Thread switching = new Thread(() -> {
            try {
                switchingStarted.countDown();
                ComposerOptions.switchConnection(context, "magpie", "group/current");
            } catch (Throwable error) { failure.set(error); }
        });
        sending.start();
        try {
            await(reserved);
            switching.start();
            await(switchingStarted);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (switching.isAlive() && switching.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline)
                Thread.yield();
            check(switching.getState() == Thread.State.BLOCKED && remoteCalled.getCount() == 1,
                    "broker switched before the existing reservation finished");
        } finally {
            finishReservation.countDown();
            join(sending);
            if (switching.getState() != Thread.State.NEW) join(switching);
        }
        check(failure.get() == null && "old-model".equals(request.getString("model")), "send-first ordering failed");
        check(remoteCalled.getCount() == 0, "switch never completed");
    }
    public static void main(String[] args) throws Exception {
        sendBeforeSwitch();
        switchWindow(false);
        switchWindow(true);
        plainReadKeepsPreparedSend();
        System.out.println("PASS ComposerConnectionTest: send-first ordering, drafts readable and stale sends refused during switch, lost reply, failed read, recovery, unchanged read");
    }
}
