package org.agentos.lab;

import java.io.IOException;
import org.json.JSONObject;

/** Only the active turn may use the read-only payment tools. */
final class PhoneVenmo {
    static JSONObject execute(JSONObject call) throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) {
            if (!NativeBridge.phoneTurnActive(call)) throw new IOException("PAYMENT_TURN_NOT_ACTIVE");
        }
        return PaymentSplitTool.execute(call.getJSONObject("arguments"));
    }
}
