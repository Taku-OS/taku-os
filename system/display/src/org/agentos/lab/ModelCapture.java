package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** SurfaceFlinger timestamps and the input dispatch fence use CLOCK_MONOTONIC. */
record ModelCapture(String mode, long beforeSequence, long dispatchEndNanos) {
    static final long FRESH_WAIT_NS = TimeUnit.MILLISECONDS.toNanos(600);

    static ModelCapture parse(String[] parts) throws IOException {
        long sequence = Long.parseLong(parts[3]);
        long end = Long.parseLong(parts[4]);
        if (!(parts[2].equals("compact") || parts[2].equals("full")) || sequence < -1
                || (sequence == -1 ? end != 0 : end <= 0 || end > System.nanoTime()))
            throw new IOException("INVALID_MODEL_CAPTURE");
        return new ModelCapture(parts[2], sequence, end);
    }

    boolean afterInput() { return beforeSequence >= 0; }

    boolean awaitSelection(CountDownLatch selected) throws InterruptedException {
        long remaining = afterInput() ? FRESH_WAIT_NS - (System.nanoTime() - dispatchEndNanos)
                : TimeUnit.SECONDS.toNanos(5);
        return selected.await(Math.max(0, remaining), TimeUnit.NANOSECONDS);
    }

    boolean accepts(long sequence, long producedNanos, long acquiredNanos) {
        return sequence > beforeSequence && (!afterInput() || (producedNanos > dispatchEndNanos
                && producedNanos <= acquiredNanos && acquiredNanos - dispatchEndNanos <= FRESH_WAIT_NS));
    }

    interface PngEncoder { void write(OutputStream out) throws IOException; }

    byte[] packet(JSONObject frame, byte[] jpeg, PngEncoder png) throws Exception {
        String mime = "image/jpeg";
        byte[] image = jpeg;
        if (mode.equals("full")) {
            mime = "image/png";
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            png.write(encoded);
            image = encoded.toByteArray();
        }
        byte[] metadata = frame.put("mime", mime).put("bytes", image.length)
                .toString().getBytes(StandardCharsets.UTF_8);
        if (image.length < 1 || image.length > 3_000_000 || metadata.length > 65536)
            throw new IOException("Invalid model frame size");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(4 + metadata.length + image.length);
        DataOutputStream packet = new DataOutputStream(bytes);
        packet.writeInt(metadata.length);
        packet.write(metadata);
        packet.write(image);
        return bytes.toByteArray();
    }
}
