package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Poll on the broker's execution worker, never in a provider Binder call. Submit the write once. */
final class NativeProviderCall {
    interface Provider { JSONObject call(String method, JSONObject input) throws Exception; }

    static JSONObject call(String uri, String method, JSONObject args, String unavailable, String error) throws Exception {
        String user = Integer.toString(PhoneAppCatalog.currentUser());
        Provider provider = (action, input) -> {
            String output = MemoryBridge.command("/system/bin/content", "call", "--user", user,
                    "--uri", uri, "--method", action, "--arg", input.toString());
            JSONObject envelope = MemoryBridge.contentResult(output);
            if (envelope == null) throw new IOException(unavailable);
            if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", error));
            return envelope.getJSONObject("result");
        };
        long timeout = timeoutSeconds(method, args);
        return await(provider.call(method, args), provider, timeout);
    }

    static long timeoutSeconds(String method, JSONObject args) {
        // The broker submits once. Only the polling window includes the approved recording duration.
        return "record_video".equals(method) ? Math.min(60, Math.max(1, args.optInt("durationSeconds"))) + 35L : 35L;
    }

    static JSONObject await(JSONObject result, Provider provider) throws Exception {
        return await(result, provider, 35);
    }

    private static JSONObject await(JSONObject result, Provider provider, long seconds) throws Exception {
        if (!result.optBoolean("pending") || !result.has("operationId")) return result;
        JSONObject ticket = new JSONObject().put("operationId", result.getString("operationId"));
        long start = System.nanoTime();
        try {
            long delay = 40;
            while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(seconds)) {
                Thread.sleep(delay);
                result = provider.call("operation/status", ticket);
                if (!result.optBoolean("pending") || !result.has("operationId")) return result;
                delay = Math.min(500, delay * 2);
            }
            cancel(provider, ticket);
            throw new IOException("OPERATION_TIMEOUT");
        } catch (InterruptedException interrupted) {
            cancel(provider, ticket);
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    private static void cancel(Provider provider, JSONObject ticket) {
        try { provider.call("operation/cancel", ticket); }
        catch (Exception ignored) { /* A completed or non-cancellable write must not be retried. */ }
    }
    private NativeProviderCall() {}
}
