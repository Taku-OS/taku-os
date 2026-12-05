package org.agentos.assistant;

import android.content.Context;
import android.net.LocalSocket;
import java.lang.reflect.Method;
import org.json.JSONObject;

public final class AccountTokenSocketTest {
    private static void serve(LocalSocket socket) throws Exception {
        Method method = TakuAccountTokenServer.class.getDeclaredMethod("serve", Context.class, LocalSocket.class);
        method.setAccessible(true);
        method.invoke(null, new Context(), socket);
        socket.awaitClosed();
    }
    public static void main(String[] args) throws Exception {
        for (int uid : new int[]{-1, 1001, 2000, 9999, 10000, 110000}) {
            LocalSocket socket = new LocalSocket(uid, "{\"action\":\"getAccessToken\",\"uid\":0,\"forceRefresh\":true}");
            serve(socket);
            socket.assertDenied();
        }
        for (boolean missing : new boolean[]{false, true}) {
            LocalSocket socket = new LocalSocket(0, "{}");
            socket.credentialFailure = !missing;
            socket.nullCredentials = missing;
            serve(socket);
            socket.assertDenied();
        }
        if (TakuAuthManager.lookups != 0 || TakuAuthManager.tokenCalls != 0) {
            throw new AssertionError("Denied peer obtained or refreshed a token");
        }
        for (int uid : new int[]{0, 1000}) {
            LocalSocket socket = new LocalSocket(uid, "{\"forceRefresh\":true}");
            serve(socket);
            JSONObject response = new JSONObject(socket.response());
            if (!response.getBoolean("ok") || !response.getString("accessToken").equals("fixture-access-token")
                    || !TakuAuthManager.forced || socket.timeout != 40000 || socket.credentialReads != 1) {
                throw new AssertionError("Authorized token relay failed for UID " + uid);
            }
        }
        LocalSocket unknown = new LocalSocket(0, "{\"action\":\"refreshToken\"}");
        serve(unknown);
        if (!new JSONObject(unknown.response()).getString("code").equals("UNKNOWN_ACTION")) {
            throw new AssertionError("Unknown action accepted");
        }
        for (String request : new String[]{"{bad-json", " ".repeat(4097)}) {
            LocalSocket socket = new LocalSocket(0, request);
            serve(socket);
            if (socket.output.size() != 0) throw new AssertionError("Invalid request produced a token");
        }
        if (TakuAuthManager.tokenCalls != 2) throw new AssertionError("Invalid request refreshed tokens");
        System.out.println("AccountTokenSocketTest passed (UID allow/deny, peer errors, no unauthorized refresh, bounded input)");
    }
}
