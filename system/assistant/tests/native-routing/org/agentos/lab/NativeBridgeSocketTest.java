package org.agentos.lab;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.IntPredicate;
import org.json.JSONObject;

public final class NativeBridgeSocketTest {
    private static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
    }

    public static void main(String[] args) throws Exception {
        IntPredicate unexpected = uid -> { throw new AssertionError("Unexpected policy lookup: " + uid); };
        IntPredicate policy = uid -> uid == 10042;
        JSONObject state = new JSONObject().put("op", "state").put("uid", 0);
        JSONObject plugin = new JSONObject().put("op", "rpc").put("method", "plugin/list");
        check(NativeBridge.isCallerAuthorized(0, state, unexpected), "root");
        check(NativeBridge.isCallerAuthorized(1000, state, unexpected), "system");
        check(NativeBridge.isCallerAuthorized(2000, plugin, unexpected), "shell plugin RPC");
        check(!NativeBridge.isCallerAuthorized(2000, state, unexpected), "shell ordinary RPC");
        check(!NativeBridge.isCallerAuthorized(10042, state, unexpected), "grant still requires a plugin request");
        check(NativeBridge.isCallerAuthorized(10042, plugin, policy), "permission center grant");
        check(!NativeBridge.isCallerAuthorized(10043, plugin, policy), "permission center denial");
        check(!NativeBridge.isCallerAuthorized(1001, plugin, policy), "unrecognized system service");
        JSONObject invalidSetting = new JSONObject().put("op", "rpc").put("method", "config/value/write")
                .put("params", new JSONObject().put("keyPath", "unrelated").put("value", true)
                        .put("mergeStrategy", "upsert"));
        check(!NativeBridge.isCallerAuthorized(2000, invalidSetting, unexpected), "unrelated config write");
        JSONObject steer = new JSONObject().put("op", "rpc").put("method", "turn/steer").put("userWords", true);
        String assistant = NativeBridge.domain("u:r:taku_system_app:s0:c512,c768");
        check("taku_system_app".equals(assistant) && "system_app".equals(NativeBridge.domain("u:r:system_app:s0"))
                && NativeBridge.domain("garbage") == null && NativeBridge.domain("u:object_r:taku_data_file:s0") == null,
                "the peer's SELinux domain is read from its context");
        check(NativeBridge.userWords(1000, assistant, steer), "the Taku app's steer marked as the user's words");
        check(!NativeBridge.userWords(1000, assistant, new JSONObject().put("op", "rpc").put("method", "turn/steer")), "an unmarked steer");
        for (int uid : new int[]{0, 2000, 10042})
            check(!NativeBridge.userWords(uid, assistant, steer), "the user's-words mark ignored from UID " + uid);
        // On the ROM every agent command is UID 1000 as well: only the assistant's domain counts, and an unreadable one fails closed.
        for (String worker : new String[]{"taku_agent_worker", "taku_broker", "su", "untrusted_app", null})
            check(!NativeBridge.userWords(1000, worker, steer), "the user's-words mark ignored from UID 1000 in domain " + worker);

        for (String action : new String[]{"chatsSwitch","shadowChanged","compareInvitation","decisionSubscriptions","personalTasks","personalTaskResult","calendarDelivery"}) {
            JSONObject notice = new JSONObject().put("op", "memory").put("action", action);
            check(NativeBridge.memoryCaller(1000, () -> assistant, notice), "accept Memory change notices from the assistant");
            check(NativeBridge.memoryCaller(1000, () -> "system_app", notice), "also accept the development assistant domain");
            for (String other : new String[]{"taku_agent_worker", "taku_broker", "untrusted_app", null})
                check(!NativeBridge.memoryCaller(1000, () -> other, notice), "reject Memory change notices from " + other);
            for (int uid : new int[]{0, 2000, 10042})
                check(!NativeBridge.memoryCaller(uid, () -> assistant, notice), "require system UID for Memory change notices");
        }
        check(NativeBridge.memoryCaller(1000, () -> { throw new AssertionError("unexpected domain lookup"); },
                        new JSONObject().put("action", "models")),
                "other authorized memory operations do not need the assistant domain");

        byte[] json = ("{}" + " ".repeat(1_999_998)).getBytes(StandardCharsets.UTF_8);
        check(NativeBridge.readAuthorizedRequest(new ByteArrayInputStream(json), 0, unexpected).isEmpty(), "exact byte limit");
        // Apps are checked before anything is read and may send at most 64 KB.
        ByteArrayInputStream oversized = new ByteArrayInputStream(
                (plugin + " ".repeat(NativeBridge.MAX_APP_REQUEST + 102 - plugin.toString().length())).getBytes(StandardCharsets.UTF_8));
        try {
            NativeBridge.readAuthorizedRequest(oversized, 10042, policy);
            throw new AssertionError("Oversized app request reached JSON parsing");
        } catch (IOException expected) {
            check("Message exceeds the limit".equals(expected.getMessage()), "bounded rejection");
            check(oversized.available() == 101, "read stops at the first byte past the app limit");
        }
        byte[] pluginBytes = plugin.toString().getBytes(StandardCharsets.UTF_8);
        ByteArrayInputStream denied = new ByteArrayInputStream(pluginBytes);
        check(NativeBridge.readAuthorizedRequest(denied, 10043, policy) == null, "denied plugin request does not reach dispatch");
        check(denied.available() == pluginBytes.length, "a denied app's request is never read");
        ByteArrayInputStream system = new ByteArrayInputStream(pluginBytes);
        check(NativeBridge.readAuthorizedRequest(system, 1001, unexpected) == null && system.available() == pluginBytes.length,
                "unrecognized system service is refused without reading or a policy lookup");
        check(NativeBridge.readAuthorizedRequest(new ByteArrayInputStream(pluginBytes), 2000, unexpected) != null,
                "shell plugin request needs no policy lookup");
        System.out.println("NativeBridgeSocketTest passed (38 checks)");
    }
}
