package org.agentos.lab;

/** Vault foreground-app lookup is outside the routing fixture. */
final class TaskBroker {
    static String command(String... args) {
        throw new AssertionError("Device commands require Android");
    }
}
