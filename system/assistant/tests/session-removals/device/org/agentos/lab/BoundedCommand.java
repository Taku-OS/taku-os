package org.agentos.lab;

import java.io.File;

/** The device's shell for the broker run on a host: every command reports success, as `content call` prints it. */
final class BoundedCommand {
    static String run(File directory, long timeoutMs, String... arguments) {
        return "Result: Bundle[{result={\"ok\":true}}]";
    }
}
