package org.agentos.assistant;

import java.io.File;

/** The key saved before Magpie, without Android's keystore. */
final class JevCredentialStore {
    static volatile String key;
    JevCredentialStore(File directory) {}
    boolean configured() { return key != null; }
    String read() { return key; }
    void clear() { key = null; }
}
