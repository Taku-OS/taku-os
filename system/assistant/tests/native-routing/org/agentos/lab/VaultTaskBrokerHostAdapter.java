package org.agentos.lab;

import java.io.File;

/** Vault foreground-app lookup and the subject-crop ledger are outside the routing fixture. */
final class TaskBroker {
    static String command(String... args) {
        throw new AssertionError("Device commands require Android");
    }
    static String read(File file) {
        throw new AssertionError("The routing fixture saves no subject crops");
    }
    static void write(File file, String text) {
        throw new AssertionError("The routing fixture saves no subject crops");
    }
}
