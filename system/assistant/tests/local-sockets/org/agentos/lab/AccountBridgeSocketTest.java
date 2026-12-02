package org.agentos.lab;

import android.net.LocalServerSocket;
import android.net.LocalSocket;

public final class AccountBridgeSocketTest {
    private static void serve(LocalSocket socket) throws Exception {
        LocalServerSocket.enqueue("taku-agent-account", socket);
        socket.awaitClosed();
    }
    public static void main(String[] args) throws Exception {
        AccountBridge.start();
        for (int uid : new int[]{-1, 1001, 2000, 9999, 10000, 110000}) {
            LocalSocket socket = new LocalSocket(uid, "{\"uid\":0}");
            serve(socket);
            socket.assertDenied();
        }
        for (boolean missing : new boolean[]{false, true}) {
            LocalSocket socket = new LocalSocket(0, "");
            socket.credentialFailure = !missing;
            socket.nullCredentials = missing;
            serve(socket);
            socket.assertDenied();
        }
        if (AgentAccount.calls != 0) throw new AssertionError("Denied caller read the account");
        // Verify the listener survives rejected peers and credential lookup errors.
        for (int uid : new int[]{0, 1000}) {
            LocalSocket socket = new LocalSocket(uid, "");
            serve(socket);
            if (!socket.response().equals("{\"state\":\"signed-out\"}")
                    || socket.inputReads != 0 || socket.timeout != 2000 || socket.credentialReads != 1) {
                throw new AssertionError("Account snapshot denied or changed for UID " + uid);
            }
        }
        if (AgentAccount.calls != 2) throw new AssertionError("Unexpected account reads");
        System.out.println("AccountBridgeSocketTest passed (UID allow/deny, peer errors, listener recovery)");
    }
}
