package org.agentos.lab;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

final class PhoneSubgoalProbeSession implements PhoneSubgoalSurface.Probe {
    private static final int EXIT_GRACE_MS = 200;
    private static final int KILL_GRACE_MS = 100;

    @FunctionalInterface
    interface ProcessStarter {
        Process start() throws IOException;
    }

    private final ProcessStarter starter;
    private Process process;
    private BufferedInputStream replies;

    PhoneSubgoalProbeSession() {
        this(() -> new ProcessBuilder(PhoneSubgoalSurfaceProbe.command("--loop"))
                .redirectError(ProcessBuilder.Redirect.appendTo(new File("/dev/null"))).start());
    }

    PhoneSubgoalProbeSession(ProcessStarter starter) {
        this.starter = starter;
    }

    @Override
    public PhoneSubgoalSurface.Snapshot inspect(PhoneExecutionScreens.Screen screen, String packageName,
                                                List<PhoneSubgoalSurface.SurfaceProfile> profiles,
                                                PhoneSubgoalDeadline deadline) throws Exception {
        return PhoneSubgoalSurface.inspect(screen, packageName, profiles, deadline, this::read);
    }

    String read(int display, PhoneSubgoalDeadline deadline) throws Exception {
        if (!PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread())
            throw PhoneSubgoalSurface.unavailable();
        try {
            deadline.check();
            if (process == null) start();
            var input = process.getOutputStream();
            input.write((display + "\n").getBytes(StandardCharsets.UTF_8));
            input.flush();

            BufferedInputStream replyStream = replies;
            var response = new FutureTask<>(() ->
                    PhoneSubgoalSurfaceProbe.readLine(replyStream, PhoneSubgoalSurfaceProbe.MAX_BYTES));
            try (var stopping = deadline.closeOnStop(() -> response.cancel(true))) {
                PhoneSubgoalDeadline.daemon(response, "phone-subgoal-probe-reply").start();
                String line = response.get(deadline.remainingMs(), TimeUnit.MILLISECONDS);
                deadline.check();
                if (line == null || !process.isAlive()) throw PhoneSubgoalSurface.unavailable();
                return line;
            } catch (CancellationException stopped) {
                deadline.check();
                throw PhoneSubgoalSurface.unavailable();
            }
        } catch (Exception failed) {
            close();
            throw failed;
        }
    }

    private void start() throws IOException {
        PhoneTextInput.requireAutomationQuiescent();
        // Keep the connection exclusive after the caller releases its per-inspection lock hold.
        PhoneTextInput.AUTOMATION_LOCK.lock();
        try {
            process = starter.start();
            replies = new BufferedInputStream(process.getInputStream());
        } finally {
            if (process == null) PhoneTextInput.AUTOMATION_LOCK.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        Process child = process;
        if (child == null) return;
        process = null;
        try {
            try {
                child.getOutputStream().close();
            } finally {
                if (!awaitExit(child, EXIT_GRACE_MS)) {
                    PhoneTextInput.holdUnconfirmedAutomation(child);
                    child.destroyForcibly();
                    if (!awaitExit(child, KILL_GRACE_MS)) throw new IOException("AUTOMATION_CLEANUP_UNVERIFIED");
                }
                replies.close();
            }
        } finally {
            replies = null;
            PhoneTextInput.AUTOMATION_LOCK.unlock();
        }
    }

    private static boolean awaitExit(Process child, int millis) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        boolean interrupted = Thread.interrupted();
        try {
            while (child.isAlive()) {
                long remaining = end - System.nanoTime();
                if (remaining <= 0) return false;
                try {
                    return child.waitFor(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException stopped) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
