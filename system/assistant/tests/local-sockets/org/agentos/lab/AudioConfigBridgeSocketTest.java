package org.agentos.lab;

import android.app.ActivityThread;
import android.net.LocalSocket;
import java.lang.reflect.Method;
import org.json.JSONObject;

public final class AudioConfigBridgeSocketTest {
    private static final int AUDIO_UID = 10123;
    private static void serve(LocalSocket socket) throws Exception {
        Method method = AudioConfigBridge.class.getDeclaredMethod("serve", LocalSocket.class);
        method.setAccessible(true);
        method.invoke(null, socket);
        socket.awaitClosed();
    }
    private static void denied(LocalSocket socket) throws Exception {
        int reads = SystemAi.reads, writes = SystemAi.writes, credentials = NativeBridge.byok.credentialCalls;
        serve(socket);
        socket.assertDenied();
        if (SystemAi.reads != reads || SystemAi.writes != writes || NativeBridge.byok.credentialCalls != credentials) {
            throw new AssertionError("Unauthorized peer reached settings or credentials");
        }
    }
    public static void main(String[] args) throws Exception {
        for (int uid : new int[]{-1, 0, 1000, 1001, 2000, 9999, 10000, 110000}) {
            ActivityThread.reset();
            ActivityThread.packages = new String[]{"com.example.untrusted"};
            denied(new LocalSocket(uid, "{\"op\":\"falCredential\",\"uid\":10123,\"packageName\":\"org.agentos.audio\"}\n"));
            if (ActivityThread.packageUid != uid) throw new AssertionError("Used payload identity");
        }
        for (String[] packages : new String[][]{null, {}, {"org.agentos.audio.evil"},
                {"org.agentos.audio", "com.example.shared"}, {null}}) {
            ActivityThread.reset();
            ActivityThread.packages = packages;
            denied(new LocalSocket(AUDIO_UID, "{\"op\":\"subscribe\"}\n"));
        }
        for (int signature : new int[]{-1, -2, -3, 1}) {
            ActivityThread.reset();
            ActivityThread.signatureResult = signature;
            denied(new LocalSocket(AUDIO_UID, "{\"op\":\"settings\",\"action\":\"setAudioEnabled\",\"enabled\":false}\n"));
            if (ActivityThread.signatureUid != AUDIO_UID || ActivityThread.signatureTarget != 1000) {
                throw new AssertionError("Signature was not checked against platform UID");
            }
        }
        for (int failure = 0; failure < 5; failure++) {
            ActivityThread.reset();
            ActivityThread.unavailable = failure == 0;
            ActivityThread.packageFailure = failure == 1;
            ActivityThread.signatureFailure = failure == 2;
            LocalSocket socket = new LocalSocket(AUDIO_UID, "{\"op\":\"liveCredential\"}\n");
            socket.credentialFailure = failure == 3;
            socket.nullCredentials = failure == 4;
            denied(socket);
        }
        ActivityThread.reset();
        for (String request : new String[]{"{\"op\":\"read\"}",
                "{\"op\":\"settings\",\"action\":\"read\"}",
                "{\"op\":\"settings\",\"action\":\"setAudioEnabled\",\"enabled\":false}",
                "{\"op\":\"falCredential\"}", "{\"op\":\"liveCredential\"}"}) {
            LocalSocket socket = new LocalSocket(AUDIO_UID, request + "\n");
            serve(socket);
            if (!new JSONObject(socket.response()).getBoolean("ok") || socket.timeout != 5000
                    || socket.inputReads != 1 || socket.credentialReads != 1) {
                throw new AssertionError("Signed audio host denied: " + request);
            }
        }
        if (SystemAi.writes != 1 || NativeBridge.byok.credentialCalls != 2) {
            throw new AssertionError("Authorized operations did not execute exactly once");
        }
        LocalSocket subscription = new LocalSocket(AUDIO_UID, "{\"op\":\"subscribe\"}\n");
        subscription.disconnectAfterFlush = true;
        serve(subscription);
        if (!new JSONObject(subscription.response()).getBoolean("enabled")) {
            throw new AssertionError("Authorized subscriber did not receive settings");
        }
        var subscribers = AudioConfigBridge.class.getDeclaredField("subscribers");
        subscribers.setAccessible(true);
        if (!((java.util.Map<?, ?>) subscribers.get(null)).isEmpty()) {
            throw new AssertionError("Disconnected/denied subscriber retained");
        }
        System.out.println("AudioConfigBridgeSocketTest passed (package, shared UID, signature, errors, reads/writes/credentials)");
    }
}
