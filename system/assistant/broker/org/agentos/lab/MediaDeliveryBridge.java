package org.agentos.lab;

import java.io.*;
import java.util.UUID;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Native phone tool adapter to the Assistant's permission-checked media delivery provider. */
final class MediaDeliveryBridge {
    static JSONObject save(String thread, JSONObject args) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(16);
        // Use an ID known before Binder submission so a timed-out submit can also be canceled.
        String id = UUID.randomUUID().toString();
        JSONObject request = new JSONObject(args.toString()).put("thread", thread).put("jobId", id);
        boolean complete = false;
        try {
            JSONObject submitted = call("submit_native", request.toString(), deadline);
            if (!id.equals(submitted.optString("jobId"))) throw new IOException("MEDIA_DELIVERY_UNAVAILABLE");
            long delayMs = 1_000;
            while (deadline - System.nanoTime() > 0) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) break;
                Thread.sleep(Math.min(delayMs, remainingMs));
                JSONObject status = call("status", id, deadline);
                switch (status.getString("state")) {
                    case "complete" -> {
                        JSONObject receipt = status.getJSONObject("receipt");
                        complete = true;
                        return receipt;
                    }
                    case "pending" -> delayMs = Math.min(10_000, delayMs * 2);
                    default -> throw new IOException("MEDIA_DELIVERY_UNAVAILABLE");
                }
            }
            throw new IOException("MEDIA_DELIVERY_TIMEOUT");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw stopped;
        } finally {
            if (!complete) cancel(id);
        }
    }

    private static void cancel(String id) {
        boolean interrupted = Thread.interrupted();
        try {
            call("cancel_native", id, System.nanoTime() + TimeUnit.SECONDS.toNanos(3));
        } catch (InterruptedException stopped) {
            interrupted = true;
        } catch (Exception unavailable) {
            // The provider may already have completed the job or rejected the submission.
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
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
            JSONObject envelope = MemoryBridge.contentResult(output);
            if (process.exitValue() != 0 || envelope == null) throw new IOException("MEDIA_DELIVERY_UNAVAILABLE");
            if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "MEDIA_DELIVERY_FAILED"));
            return envelope.getJSONObject("result");
        } finally { process.destroyForcibly(); reader.cancel(true); }
    }
}
