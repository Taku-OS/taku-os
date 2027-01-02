package org.agentos.lab;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Exercise the real SystemAi and MagpieSettings, stopping at the first Android settings read. */
public final class SystemAiStartupLockTest {
    static final class SettingsRead extends RuntimeException {}

    public static void main(String[] args) throws Exception {
        check("read");
        check("register");
        check("configure");
        System.out.println("SystemAi startup lock tests passed");
    }

    private static void check(String action) throws Exception {
        SystemAi.CONFIG_CACHE.invalidate();
        SystemAi.migrationChecked = true;
        SystemAi.migrationsReady = false;
        JSONObject request = new JSONObject().put("action", action)
                .put("consumer", "ime").put("patch", new JSONObject());
        FutureTask<Void> coldRead = new FutureTask<>(() -> {
            try {
                SystemAi.control(request);
                throw new AssertionError("Missing settings lookup for " + action);
            } catch (SettingsRead expected) {
                return null;
            }
        });
        Thread reader = new Thread(coldRead, "SystemAi-" + action);
        reader.setDaemon(true);
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        // Hold the same monitor as MagpieSettings.startup(). ART may need SystemAi.class
        // while resolving SystemAi.SETTINGS, so a reader waiting here must leave it free.
        synchronized (MagpieSettings.class) {
            reader.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                ThreadInfo info = threads.getThreadInfo(new long[]{reader.getId()}, true, false)[0];
                if (info != null && info.getLockOwnerId() == Thread.currentThread().getId()) {
                    for (var held : info.getLockedMonitors()) {
                        if (held.getIdentityHashCode() == System.identityHashCode(SystemAi.class)) {
                            throw new AssertionError(action + " holds SystemAi.class while waiting for Magpie");
                        }
                    }
                    break;
                }
                if (coldRead.isDone()) coldRead.get();
                if (coldRead.isDone() || System.nanoTime() >= deadline) {
                    throw new AssertionError(action + " never waited for Magpie startup");
                }
                Thread.sleep(2);
            }
        }
        coldRead.get(5, TimeUnit.SECONDS);
    }
}

// Only this test's classpath shadows TaskBroker. Never execute a host settings command.
final class TaskBroker {
    static String command(String... args) {
        if (!Thread.holdsLock(MagpieSettings.class) || Thread.holdsLock(SystemAi.class)) {
            throw new AssertionError("Incorrect monitor ownership during migration");
        }
        throw new SystemAiStartupLockTest.SettingsRead();
    }
}
