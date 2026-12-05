package org.agentos.assistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import java.util.LinkedHashMap;
import java.util.Map;
import org.agentos.lab.OneTimeCodeFilter;
import org.json.JSONObject;

/**
 * The `sms` proactive event source. Receives {@code SMS_RECEIVED} (sent only by the telephony stack; the
 * receiver requires {@code BROADCAST_SMS}), joins multipart messages per sender, and drops every message
 * that looks like a one-time code before anything leaves this process: verification codes, dynamic
 * passwords, login PINs and pickup codes never reach the task service, the event bus or a log line.
 * The task service applies the same filter again and categorizes what remains.
 */
public final class SmsEventSource extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;
        SmsMessage[] parts;
        try { parts = Telephony.Sms.Intents.getMessagesFromIntent(intent); }
        catch (RuntimeException malformed) { return; }
        if (parts == null || parts.length == 0) return;
        Map<String, StringBuilder> bodies = new LinkedHashMap<>();
        Map<String, Long> times = new LinkedHashMap<>();
        for (SmsMessage part : parts) {
            if (part == null || part.getOriginatingAddress() == null) continue;
            String sender = part.getOriginatingAddress();
            bodies.computeIfAbsent(sender, s -> new StringBuilder()).append(part.getMessageBody() == null ? "" : part.getMessageBody());
            times.putIfAbsent(sender, part.getTimestampMillis());
        }
        if (bodies.isEmpty()) return;
        Context app = context.getApplicationContext();
        PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                for (Map.Entry<String, StringBuilder> message : bodies.entrySet()) {
                    String body = message.getValue().toString();
                    // Security red line: a one-time code is discarded here, silently and completely.
                    if (OneTimeCodeFilter.matches(body)) continue;
                    String sender = message.getKey();
                    DeviceEventSources.publish("sms", new JSONObject().put("sender", sender).put("body", body)
                            .put("receivedAt", times.getOrDefault(sender, System.currentTimeMillis()))
                            .put("contactName", DeviceEventSources.contactName(app, sender)));
                }
            } catch (Exception failure) {
                android.util.Log.w(DeviceEventSources.TAG, "SMS event not published: " + failure.getClass().getSimpleName());
            } finally {
                pending.finish();
            }
        }, "sms-events").start();
    }
}
