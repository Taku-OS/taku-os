package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real discovery, preflight and lifetime management, with in-process ACP transport only. */
public final class AcpDriversTest {
    private static int checks;
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        String thread = UUID.randomUUID().toString();
        RuntimeAdapter fourth = RuntimeAdapter.provisioned("sample_acp","Sample","sample-acp");
        RuntimeRegistry registry = new RuntimeRegistry(RuntimeAdapter.codex(), RuntimeAdapter.antigravity(),
                RuntimeAdapter.claude(), fourth);
        AgyAcpSessions previous = NativeBridge.agySessions;
        File file = Files.createTempFile("pool", ".json").toFile();
        Files.delete(file.toPath());
        AgyAcpSessions sessions = new AgyAcpSessions(file, AgyAcpSessions.MAX_BYTES, registry);
        NativeBridge.agySessions = sessions;
        String rev = sessions.select(thread, fourth.id, "0", "", "").getString("revision");
        var owner = new AtomicReference<Object>();
        var events = new AgyAcpRuntimeTest.Events() {
            @Override public JSONArray mcpServers(String thread, Object connection) {
                owner.set(connection);
                return new JSONArray();
            }
        };
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var count = new AtomicInteger();
        var launcher = new AgyAcpRuntimeTest.Recorder();
        launcher.setup = agent -> {
            entered.countDown();
            try { proceed.await(5,TimeUnit.SECONDS); } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            agent.authStatus = "authenticated";
        };
        AcpDrivers pool = new AcpDrivers(registry, driver -> driver == fourth, driver -> {
            count.incrementAndGet();
            return new AgyAcpRuntime(registry, launcher, driver.systemBinary, sessions.forDriver(driver.id), events, Map.of());
        });
        try {
            pool.cancel(thread, ""); pool.release(thread);
            check(!pool.busy() && pool.bind(thread,new Object()) == null && count.get()==0, "no eager launches");
            JSONObject status = new JSONObject().put("agy",new JSONObject().put("installed",false));
            JSONArray first = pool.describe(status).getJSONArray("runtimes");
            check(entered.await(2,TimeUnit.SECONDS) && "checking".equals(first.getJSONObject(3).getString("state")), "discovery does not wait");
            check("missing".equals(first.getJSONObject(2).getString("state")), "uninstalled adapter");
            check(count.get()==1 && pool.describe(status).getJSONArray("choices").length()==4, "one shared probe");
            proceed.countDown();
            pool.prepare(fourth.id,"");
            check("ready".equals(pool.status(fourth).getString("state")), "live preflight");
            var client = pool.client(fourth.id);
            var turn = AgyAcpRuntimeTest.turn(thread,"wait","ask");
            var running = AgyAcpRuntimeTest.async(client, turn);
            check(launcher.last().promptStarted.await(5,TimeUnit.SECONDS) && pool.busy(), "prompt is active");
            check(pool.activeTurn(thread).equals(turn.turnId) && pool.bind(thread,new Object())==null,"owner and active turn");
            var ticket = pool.bind(thread,owner.get());
            check(ticket!=null && ticket.live(),"same worker and driver");
            pool.cancel(thread,turn.turnId);
            check("interrupted".equals(running.get(5,TimeUnit.SECONDS).status) && !ticket.live(), "cancel retires ticket");
            sessions.select(thread,"codex",rev,"","");
            pool.release(thread);
            check(!pool.busy() && count.get()==1 && pool.bind(thread,owner.get())==null,"cleanup across driver change");
            client.close();
            launcher.setup = agent -> {agent.authStatus="unauthenticated";};
            try {pool.prepare(fourth.id,""); throw new AssertionError("trusted stale status");}
            catch (IOException denied) {check("ACP_SIGN_IN_REQUIRED".equals(denied.getMessage()), "live auth beats cached display");}
        } finally {
            proceed.countDown();
            if (count.get()!=0) pool.client(fourth.id).close();
            NativeBridge.agySessions = previous;
            Files.deleteIfExists(file.toPath());
        }
        System.out.println("AcpDriversTest: "+checks+" checks passed (test-only transport)");
    }
}
