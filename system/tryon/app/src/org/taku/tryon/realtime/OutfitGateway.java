// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.taku.cosplay.api.CosplayContract;
import org.taku.tryon.contract.OutfitContract;

/** Home can stage a confirmed screen crop, never start a camera or model through a provider call. */
public final class OutfitGateway {
    private OutfitGateway() {}

    public static boolean handles(String method) {
        return OutfitContract.STATUS.equals(method) || OutfitContract.PREPARE.equals(method)
                || OutfitContract.CANCEL.equals(method);
    }

    public static Bundle call(Context context, String method, String arg, Bundle extras, String callingPackage) {
        boolean status = OutfitContract.STATUS.equals(method);
        if (!status && !LegacyCosplayGateway.trustedAssistant(context, Binder.getCallingUid(), callingPackage))
            return reply(false, "Only Taku Home can prepare a confirmed outfit.");
        long identity = Binder.clearCallingIdentity();
        try {
            if (arg != null && !arg.isEmpty()) return reply(false, "Unexpected argument.");
            if (status) {
                if (extras != null && !extras.isEmpty()) return reply(false, "Unexpected status arguments.");
                boolean busy = CallTryOnService.busy() || ReferenceImport.writing();
                RealtimeCallConfiguration config = TryOnController.configuration(context, TryOnController.OUTFIT);
                boolean key = config.hasKey(context);
                Bundle result = reply(true, busy ? TryOnFeedback.message("busy")
                        : key ? "Ready to try on this outfit." : config.missingShoppingKeyMessage());
                result.putBoolean("ready", !busy && key);
                result.putBoolean("setupRequired", !busy && !key);
                return result;
            }
            if (OutfitContract.CANCEL.equals(method)) {
                if (extras == null || !extras.keySet().equals(Set.of("schema", "ticket"))
                        || !OutfitContract.SCHEMA.equals(extras.get("schema"))
                        || !(extras.get("ticket") instanceof String) || !CosplayPolicy.validTicket(extras.getString("ticket")))
                    return reply(false, "Invalid cancellation.");
                CosplayRequestStore.discardOutfit(extras.getString("ticket"));
                return reply(true, "Pending outfit preview cancelled.");
            }
            return prepare(extras);
        } catch (RuntimeException | OutOfMemoryError invalid) {
            return reply(false, "This request is unavailable. Ask Taku again from the original image.");
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static Bundle prepare(Bundle extras) {
        if (extras == null || extras.size() != CosplayPolicy.OUTFIT_FIELDS.size() || !(extras.get("jpeg") instanceof byte[] bytes)
                || bytes.length > CosplayContract.MAX_JPEG_BYTES)
            return reply(false, "Invalid outfit image.");
        byte[] image = bytes.clone();
        try {
            Map<String, Object> fields = new HashMap<>();
            for (String name : extras.keySet()) fields.put(name, "jpeg".equals(name) ? image : extras.get(name));
            String target = OutfitContract.CHARACTER_COMMAND.equals(fields.get("command")) ? CosplayPolicy.TARGET_SCREEN_CHARACTER
                    : OutfitContract.MEETING_COMMAND.equals(fields.get("command")) ? CosplayPolicy.TARGET_SCREEN_MEETING
                    : CosplayPolicy.TARGET_SCREEN_OUTFIT;
            CosplayPolicy.validateForTarget(fields, SystemClock.elapsedRealtime(), target);
            if (!LegacyCosplayGateway.validJpeg(image)) return reply(false, "Invalid outfit image.");
            if (CallTryOnService.busy() || ReferenceImport.writing()) return reply(false, TryOnFeedback.message("busy"));
            long now = SystemClock.elapsedRealtime();
            CosplayPolicy.Request request = CosplayPolicy.validateForTarget(fields, now, target);
            CosplayRequestStore.Prepared ticket = CosplayRequestStore.prepare(request, now);
            Bundle result = reply(true, "Ready to open the outfit preview.");
            result.putString("ticket", ticket.ticket());
            result.putLong("expiresAtElapsedMs", ticket.expiresAtElapsedMs());
            return result;
        } finally {
            Arrays.fill(image, (byte) 0);
        }
    }

    private static Bundle reply(boolean ok, String message) {
        Bundle result = new Bundle();
        result.putString("schema", OutfitContract.SCHEMA);
        result.putBoolean("ok", ok);
        result.putString("userMessage", message);
        return result;
    }
}
