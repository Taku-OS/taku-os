package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Standalone fixture only: reserve the broker socket to prevent a second UiAutomation connection. */
public final class PhoneTextInputAcceptanceProbe {
    public static void main(String[] args) {
        try (android.net.LocalServerSocket reservation = new android.net.LocalServerSocket("taku-agent-native")) {
            if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper();
            byte[] bytes = System.in.readNBytes(32769);
            if (bytes.length > 32768) throw new IllegalArgumentException("Input limit");
            JSONObject request = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            int displayId = request.getInt("displayId");
            String text = request.getString("text");
            if (request.has("webUser")) PhoneTextInput.enterWeb(displayId, request.getInt("webUser"), text);
            else PhoneTextInput.enter(displayId, text);
            System.out.println("OK");
            System.exit(0);
        } catch (Exception error) {
            System.out.println("ERROR: " + error.getMessage());
            System.exit(1);
        }
    }
}
