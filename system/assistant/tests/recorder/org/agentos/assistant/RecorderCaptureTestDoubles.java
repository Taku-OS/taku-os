package org.agentos.assistant;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.function.Consumer;

/** No audio is captured or generated on the host: files contain an arbitrary byte marker. */
final class RecorderCapture {
    static volatile boolean failStart, failStop, running, claimed, busy;
    static void claim(Context context) throws IOException {
        if (busy || claimed) throw new IOException("RESOURCE_BUSY");
        claimed=true;
    }
    static void releaseClaim(Context context) { claimed=false; }
    static Consumer<String> failed;
    private final File file;
    RecorderCapture(File file, long maxBytes, Consumer<String> failure) {
        if (maxBytes != 64L * 1024 * 1024) throw new AssertionError("Capture size cap");
        this.file = file; failed = failure;
    }
    void start() throws IOException {
        if (failStart) throw new IOException("RECORDING_NOT_STARTED");
        if (!VoiceRecorderService.visible) throw new AssertionError("Foreground host precedes capture");
        running = true;
    }
    void stop() throws IOException {
        running = false;
        if (failStop) throw new IOException("RECORDING_FINALIZE_FAILED");
        Files.write(file.toPath(), new byte[]{1, 2, 3, 4});
    }
    void release() { running = false; }
}
final class VoiceRecorderService {
    static volatile boolean failAcquire, visible;
    static volatile int warnings;
    static volatile java.util.concurrent.CountDownLatch ready;
    static VoiceRecorderService last;
    private final Context context;
    VoiceRecorderService(Context context) { this.context = context; }
    static VoiceRecorderService acquire(Context context, String sessionId) throws Exception {
        if (ready != null && !ready.await(2, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("service timeout");
        if (failAcquire) throw new IOException("host unavailable");
        visible = true; return last = new VoiceRecorderService(context);
    }
    static void release(Context context, String sessionId) { visible = false; }
    static void warnSilenced(Context context) { warnings++; }
    Context getApplicationContext() { return context; }
}
