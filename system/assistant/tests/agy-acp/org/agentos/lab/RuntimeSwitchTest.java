package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the actual binding store, history selector and ACP approval mapping without a device. */
public final class RuntimeSwitchTest {
    private static int checks;
    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
        checks++;
    }
    private static JSONObject turn(String id, String text, String state) throws Exception {
        return new JSONObject().put("id", id).put("status", state).put("items", new JSONArray()
            .put(new JSONObject().put("type","userMessage").put("content", new JSONArray()
                .put(new JSONObject().put("type","text").put("text",text))
                .put(new JSONObject().put("type","text").put("text","LOCAL_ATTACHMENT_PATH"))))
            .put(new JSONObject().put("type","toolCall").put("text","DO_NOT_REPLAY")));
    }
    public static void main(String[] args) throws Exception {
        String id = UUID.randomUUID().toString();
        File home = Files.createTempDirectory("taku-switch").toFile(), file = new File(home,"bindings.json");
        try {
            AgyAcpSessions session = new AgyAcpSessions(file);
            check("codex".equals(session.selection(id).getString("runtime")), "initial Codex");
            JSONObject selected = session.select(id, "agy_acp", "0", "gemini", "a");
            String first = selected.getString("revision");
            check(session.shared(id) && session.needsRecap(id), "handoff planned");
            session.bindAcpSession(id,"provider-local");
            check(session.select(id,"agy_acp",first,"gemini","a").getString("revision").equals(first), "idempotent");
            try { session.select(id,"codex","0","","a"); throw new AssertionError("accepted stale selection"); }
            catch (IOException expected) { check("RUNTIME_CHANGED".equals(expected.getMessage()), "stale revision"); }
            session.delivered(id,"codex");
            check(session.needsRecap(id),"stale owner acknowledgement");
            String back = session.select(id, "codex",first,"","a").getString("revision");
            check(!session.needsRecap(id),"round trip before send");
            String next = session.select(id,"agy_acp",back,"gemini","a").getString("revision");
            check(session.needsRecap(id) && session.cursor(id).isEmpty(),"failed arrival still needs full context");
            session.delivered(id,"agy_acp");
            AgyAcpSessions restart = new AgyAcpSessions(file);
            check(!restart.needsRecap(id) && restart.agy(id),"persisted across restart");
            String rev = restart.select(id,"codex",next,"","b").getString("revision");
            check(restart.cursor(id).equals("a") && restart.needsRecap(id),"returning Codex sees delta");
            check(restart.acpSession(id).equals("provider-local"),"do not lose ACP binding");
            JSONObject view = new JSONObject().put("turns",new JSONArray()
                .put(turn("a","origin","completed")).put(turn("b","second answer","completed"))
                .put(turn("c","not delivered","inProgress")).put(turn("d","cancel","interrupted"))
                .put(turn("e","验证码 482718","completed")));
            String text = RuntimeHistory.recap(view, restart.cursor(id), t -> "reply to " + t);
            check(text.contains("second answer") && text.contains("reply to b"),"carry both sides");
            for (String excluded : new String[]{"origin","not delivered","cancel","482718","LOCAL_ATTACHMENT_PATH","DO_NOT_REPLAY"})
                check(!text.contains(excluded),"excluded " + excluded);
            check(RuntimeHistory.recap(view,"", t -> "answer").contains("origin"),"fresh native session rebuild");
            check(RuntimeHistory.recap(view,"e",t -> "answer").isEmpty(),"no duplicate replay");
            check(!Files.readString(file.toPath()).contains("second answer"),"state stores no dialogue");
            AtomicInteger wins = new AtomicInteger(), stale = new AtomicInteger();
            var start = new CountDownLatch(1);
            Runnable switcher = () -> {
                try { start.await(); restart.select(id,"agy_acp",rev,"gemini","e"); wins.incrementAndGet(); }
                catch (Exception failure) { if ("RUNTIME_CHANGED".equals(failure.getMessage())) stale.incrementAndGet(); }
            };
            Thread a = new Thread(switcher), b = new Thread(switcher);
            a.start(); b.start(); start.countDown(); a.join(); b.join();
            check(wins.get()==1 && stale.get()==1,"concurrent setters");
            check(restart.cursor(id).equals("b"),"returning AGY sees its own cursor");
            String version = restart.selection(id).getString("revision");
            var agy = restart.forDriver(AgyAcpSessions.AGY);
            var cc = restart.forDriver(RuntimeRegistry.CLAUDE.id);
            String ccRev = restart.select(id, "claude_acp", version, "", "e").getString("revision");
            check(agy.removed(id) && !cc.removed(id), "revoked prior ACP owner");
            check(cc.acpSession(id).isEmpty(), "no AGY session in Claude");
            cc.bindAcpSession(id, "claude-private-id");
            check(cc.acpSession(id).equals("claude-private-id"), "Claude binding persisted");
            check(agy.acpSession(id).equals("provider-local"), "AGY binding preserved separately");
            try { agy.bindAcpSession(id,"late"); throw new AssertionError("late AGY binding accepted"); }
            catch (IOException expected) { check(agy.acpSession(id).equals("provider-local"), "late AGY cannot bind"); }
            restart.select(id, "agy_acp", ccRev, "gemini", "e");
            check(!agy.removed(id) && cc.removed(id), "provider guard on return");
            check(AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.INFERENCE, RuntimeRegistry.CLAUDE.systemBinary)
                    .equals(java.util.List.of("/system_ext/bin/claude-agent-acp")), "pinned Claude ACP command");
            try { AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.LOGIN, RuntimeRegistry.CLAUDE.systemBinary);
                  throw new AssertionError("must not sign in Claude"); }
            catch (IOException expected) { check(expected.getMessage().equals("CLAUDE_OPERATION_FORBIDDEN"), "no Claude login"); }
            restart.removalFence(id::equals);
            try { restart.select(id,"codex",restart.selection(id).getString("revision"),"","e"); throw new AssertionError("removed"); }
            catch (IOException expected) { check("THREAD_REMOVED".equals(expected.getMessage()),"removal guard"); }
            for (String action : new String[]{"accept","decline"}) {
                String prefix = action.equals("accept")?"allow":"reject";
                var choices = new JSONArray().put(new JSONObject().put("optionId","persistent").put("kind",prefix+"_always"));
                check("cancelled".equals(AgyAcpRuntime.outcome(action,choices).getString("outcome")),"no permanent approval");
                choices.put(new JSONObject().put("optionId","once").put("kind",prefix+"_once"));
                check("once".equals(AgyAcpRuntime.outcome(action,choices).optString("optionId")),"explicit once");
                choices.put(new JSONObject().put("optionId","ambiguous").put("kind",prefix+"_once"));
                check("cancelled".equals(AgyAcpRuntime.outcome(action,choices).getString("outcome")),"reject ambiguous approval");
            }
        } finally { Files.deleteIfExists(file.toPath()); Files.deleteIfExists(home.toPath()); }
        System.out.println("RuntimeSwitchTest: " + checks + " checks passed");
    }
}
