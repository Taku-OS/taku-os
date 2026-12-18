package org.agentos.lab;

import java.io.File;

/** Vault foreground-app lookup and the subject-crop ledger are outside the routing fixture. */
final class TaskBroker {
    /** The runtime folder whose composer-attachments a user's steer may name; tests point it at a temporary folder. */
    static File ROOT = new File(System.getProperty("java.io.tmpdir"), "routing-runtime");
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
