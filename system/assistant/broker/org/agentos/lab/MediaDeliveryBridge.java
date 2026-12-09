package org.agentos.lab;

import java.io.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Native phone tool adapter to the Assistant's permission-checked media delivery provider. */
final class MediaDeliveryBridge {
    static JSONObject save(JSONObject args) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(450);
        // A separate method prevents sending a network job to older synchronous providers.
        String id = call("submit", args.toString(), deadline).getString("jobId");
        while (System.nanoTime() < deadline) {
            Thread.sleep(1000);
            JSONObject status = call("status", id, deadline);
            switch (status.getString("state")) {
                case "complete": return status.getJSONObject("receipt");
                case "pending": break;
                default: throw new IOException("MEDIA_DELIVERY_UNAVAILABLE");
            }
        }
        throw new IOException("MEDIA_DELIVERY_TIMEOUT");
    }

    private static JSONObject call(String method, String arg, long deadline) throws Exception {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IOException("MEDIA_DELIVERY_TIMEOUT");
        Process process = new ProcessBuilder("/system/bin/content", "call", "--user", "0", "--uri",
                "content://org.agentos.assistant.media-delivery", "--method", method, "--arg", arg)
                .redirectErrorStream(true).start();
        FutureTask<String> reader = new FutureTask<>(() -> {
            try (InputStream in = process.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096]; int count;
                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                    if (out.size() > 16384) throw new IOException("MEDIA_RESPONSE_TOO_LARGE");
                }
                return out.toString("UTF-8");
            }
        });
        Thread thread = new Thread(reader, "media-delivery-result"); thread.setDaemon(true); thread.start();
        try {
            if (!process.waitFor(Math.min(remaining, TimeUnit.SECONDS.toNanos(10)), TimeUnit.NANOSECONDS)) {
                throw new IOException("MEDIA_DELIVERY_TIMEOUT");
            }
            String output = reader.get(2, TimeUnit.SECONDS);
            int start = output.indexOf("result="), end = output.lastIndexOf("}]");
            if (process.exitValue() != 0 || start < 0 || end < start) throw new IOException("MEDIA_DELIVERY_UNAVAILABLE");
            JSONObject envelope = new JSONObject(output.substring(start + 7, end).trim());
            if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "MEDIA_DELIVERY_FAILED"));
            return envelope.getJSONObject("result");
        } finally { process.destroyForcibly(); reader.cancel(true); }
    }
}
