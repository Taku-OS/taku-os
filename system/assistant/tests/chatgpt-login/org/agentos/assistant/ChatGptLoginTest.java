package org.agentos.assistant;

import java.io.IOException;
import kotlin.jvm.functions.Function0;
import org.json.JSONObject;

/** Why a ChatGPT sign-in could not start, as Settings (`accounts/login`) and the Home card both report it. */
public final class ChatGptLoginTest {
    private interface Call { void run() throws Exception; }

    private static void fails(String code, String refusal, Call call) throws Exception {
        TaskRequests.loginRefusal = refusal;
        try { call.run(); }
        catch (IOException failure) {
            if (!code.equals(failure.getMessage())) throw new AssertionError(refusal + ": expected " + code + ", got " + failure.getMessage());
            return;
        } finally { TaskRequests.loginRefusal = null; }
        throw new AssertionError(refusal + ": expected " + code);
    }

    private static Function0<JSONObject> view(String failure) {
        return () -> new JSONObject().put("phase", "failed").put("failure", failure);
    }

    public static void main(String[] args) throws Exception {
        String attemptFailed = "account operation failed";
        fails("LOGIN_UNREACHABLE", attemptFailed, () -> ChatGptLogin.start("chatgpt", view("network")));
        fails("LOGIN_BLOCKED", attemptFailed, () -> ChatGptLogin.start("chatgpt", view("blocked")));
        fails("LOGIN_UNAVAILABLE", attemptFailed, () -> ChatGptLogin.start("chatgpt", view("unavailable")));
        fails("ACCOUNT_UNAVAILABLE", attemptFailed, () -> ChatGptLogin.start("chatgpt", () -> { throw new IllegalStateException("no broker"); }));
        // Nothing was attempted, so the reason an earlier sign-in left in the view is not this one's.
        fails("TASK_RUNNING", "execution active", () -> ChatGptLogin.start("chatgpt", view("network")));
        fails("LOGIN_UNAVAILABLE", "Conversation service connection timed out", () -> ChatGptLogin.start("chatgpt", view("network")));

        // Settings passes the code on instead of one generic failure.
        fails("TASK_RUNNING", "execution active", () -> AssistantAccounts.INSTANCE.login("chatgpt"));
        fails("LOGIN_UNAVAILABLE", "Conversation service unavailable", () -> AssistantAccounts.INSTANCE.login("chatgptDeviceCode"));
        fails("INVALID_ACCOUNT_TYPE", "unused", () -> AssistantAccounts.INSTANCE.login("other"));
        System.out.println("PASS ChatGptLoginTest: network, refusal, running task, unreadable account, no stale reason, Settings");
    }
}
