package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Minimal host-test stub so DedicatedScreens and WorkspacePolicy compile without Android runtime. */
final class TaskBroker {
    static final File ROOT = createTempRoot();

    private static File createTempRoot() {
        try {
            File dir = Files.createTempDirectory("shortcut-engine-host-root").toFile();
            dir.deleteOnExit();
            return dir;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    static void write(File f, String content) throws Exception {
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    static String command(String... args) throws Exception {
        throw new IOException("Host test stub: TaskBroker.command not available");
    }
}
