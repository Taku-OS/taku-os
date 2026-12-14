package org.agentos.lab;

import java.io.IOException;
import org.json.JSONObject;

/** Only the active turn may use the read-only payment tools. */
final class PhoneVenmo {
    static JSONObject execute(JSONObject call) throws Exception {
        JSONObject args=call.getJSONObject("arguments");
        PhoneTextInput.AUTOMATION_LOCK.lockInterruptibly();
        try (CleanupWork.Held held=NativeBridge.lock()) {
            if(!NativeBridge.phoneTurnActive(call)) throw new IOException("PAYMENT_TURN_NOT_ACTIVE");
            return PaymentSplitTool.execute(args);
        } finally { PhoneTextInput.AUTOMATION_LOCK.unlock(); }
    }
}
