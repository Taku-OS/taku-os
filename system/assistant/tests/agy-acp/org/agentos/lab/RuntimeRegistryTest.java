package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONObject;

/** A fourth adapter is compiled into this test's registry only. No real binary, account or network. */
public final class RuntimeRegistryTest {
    private static int count;
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        count++;
    }
    private static void invalid(Runnable action) {
        try { action.run(); throw new AssertionError("invalid adapter accepted"); }
        catch (IllegalArgumentException rejected) { count++; }
    }
    public static void main(String[] args) throws Exception {
        RuntimeAdapter extra = RuntimeAdapter.provisioned("sample_acp", "Sample", "sample-acp");
        RuntimeRegistry registry = new RuntimeRegistry(RuntimeAdapter.codex(), RuntimeAdapter.antigravity(), RuntimeAdapter.claude(), extra);
        check(!RuntimeRegistry.BUILTINS.contains(extra.id), "no test runtime in production");
        check(registry.choices().getString(3).equals(extra.id), "picker order");
        check(registry.modes.contains(extra.id), "default connection");
        check(registry.forBinary(extra.systemBinary) == extra && registry.forBinary(extra.devBinary) == extra, "trusted binaries");
        try { AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.INFERENCE, extra.systemBinary); throw new AssertionError("allowlist leak"); }
        catch (IOException expected) {check(expected.getMessage().equals("AGY_BINARY_UNTRUSTED"), "product allowlist closed");}
        invalid(() -> new RuntimeRegistry(RuntimeAdapter.codex(), extra, extra));
        invalid(() -> new RuntimeRegistry(RuntimeAdapter.codex(), extra, RuntimeAdapter.provisioned("other_acp", "Other", "sample-acp")));
        invalid(() -> new RuntimeRegistry(RuntimeAdapter.codex(), RuntimeAdapter.claude(), RuntimeAdapter.provisioned("other_acp","Other","claude")));
        invalid(() -> RuntimeAdapter.provisioned("bad_acp", "Unsafe", "../bin/sh"));
        invalid(() -> RuntimeAdapter.provisioned("openai", "Bad", "sample-acp"));
        JSONObject descriptor = extra.describe("needs_login");
        check("provisioned".equals(descriptor.getString("setup")) && descriptor.getJSONArray("connections").length()==1, "no login flow");
        check(!descriptor.toString().contains("bin/") && !descriptor.toString().contains("home") && !descriptor.has("sessionField"), "private launch data");
        check(extra.capabilities.contains("chat") && !extra.capabilities.contains("queue"), "ACP capabilities");
        check(registry.require("codex").capabilities.contains("queue"), "native capabilities");
        File dir = Files.createTempDirectory("runtime-registry").toFile(), store = new File(dir,"bindings.json");
        String id = UUID.randomUUID().toString();
        AgyAcpRuntimeTest.Recorder launcher = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.Events host = new AgyAcpRuntimeTest.Events();
        AgyAcpRuntime runtime = null;
        try {
            AgyAcpSessions old = new AgyAcpSessions(store);
            String rev = old.select(id, "agy_acp", "0", "gemini", "").getString("revision");
            old.forDriver("agy_acp").bindAcpSession(id, "google-id");
            rev = old.select(id, "claude_acp", rev, "", "").getString("revision");
            old.forDriver("claude_acp").bindAcpSession(id, "claude-id");
            AgyAcpSessions sessions = new AgyAcpSessions(store, AgyAcpSessions.MAX_BYTES, registry);
            check(sessions.runtime(id).equals("claude_acp"), "read historical owner");
            rev = sessions.select(id, extra.id, rev, "", "prior").getString("revision");
            var binding = sessions.forDriver(extra.id);
            check(binding.acpSession(id).isEmpty(), "fourth has no inherited native ID");
            launcher.setup = agent -> agent.authStatus = "unauthenticated";
            runtime = new AgyAcpRuntime(registry, launcher, extra.systemBinary, binding, host, Map.of("HOME","/host","API_KEY","unused"));
            check("needs_login".equals(runtime.probe().getString("state")), "status probe");
            check(runtime.prompt(AgyAcpRuntimeTest.turn(id,"blocked","ask")).error.equals("ACP_SIGN_IN_REQUIRED"),"prompt rechecks readiness");
            check(launcher.last().methods.equals(List.of("initialize","auth/status","auth/status")),"no login, grant, session or prompt");
            check(launcher.commands.get(0).equals(List.of(extra.systemBinary)), "fixed argv");
            check(launcher.envs.get(0).get("HOME").equals(extra.home) && !launcher.envs.get(0).containsKey("API_KEY"),"private profile");
            runtime.close();
            launcher.setup = agent -> agent.authStatus = "authenticated";
            check("completed".equals(runtime.prompt(AgyAcpRuntimeTest.turn(id, "stream","ask")).status), "stream");
            String nativeId = binding.acpSession(id);
            check(!nativeId.isEmpty() && !nativeId.equals("google-id") && !nativeId.equals("claude-id"),"native session");
            runtime.close();
            check("completed".equals(runtime.prompt(AgyAcpRuntimeTest.turn(id, "again","ask")).status), "resume");
            check(launcher.last().methods.contains("session/load") && !launcher.last().methods.contains("session/new"), "loaded original session");
            AgyAcpSessions restarted = new AgyAcpSessions(store, AgyAcpSessions.MAX_BYTES, registry);
            check(restarted.forDriver(extra.id).acpSession(id).equals(nativeId), "fourth session persisted");
            check(restarted.forDriver("agy_acp").acpSession(id).equals("google-id"), "preserved AGY session");
            check(restarted.forDriver("claude_acp").acpSession(id).equals("claude-id"), "preserved Claude session");
            try { new AgyAcpSessions(store).runtime(id); throw new AssertionError("unknown owner fell back"); }
            catch (IOException expected) {check(expected.getMessage().equals("AGY_SESSIONS_UNREADABLE"), "unrecognized owner denied");}
            restarted.select(id,"codex",rev,"","reply");
            check(restarted.forDriver(extra.id).removed(id),"previous driver loses ownership");
        } finally {
            if (runtime != null) runtime.close();
            Files.deleteIfExists(store.toPath()); Files.deleteIfExists(dir.toPath());
        }
        System.out.println("RuntimeRegistryTest: " + count + " checks passed (test-only fourth ACP driver)");
    }
}
