package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Standalone fixture only: reserve the broker socket; production jar must come first on CLASSPATH. */
public final class PhoneDraftHandoffAcceptanceProbe {
    public static void main(String[] args) {
        try (android.net.LocalServerSocket reservation = new android.net.LocalServerSocket("taku-agent-native")) {
            if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper();
            byte[] bytes = System.in.readNBytes(32769);
            if (bytes.length > 32768) throw new IllegalArgumentException("INPUT_LIMIT");
            JSONObject request = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            JSONObject result = PhoneDraftHandoff.prepare(request.getString("packageName"),
                    request.getString("conversationTitle"), request.getString("text"));
            System.out.println(result.toString());
            System.exit(0);
        } catch (Exception error) {
            String code = error.getMessage();
            System.out.println("ERROR: " + (code != null && code.matches("[A-Z_]+") ? code : "PROBE_FAILED"));
            System.exit(1);
        }
    }
}
