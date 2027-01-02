package org.agentos.notebook;

import java.security.GeneralSecurityException;

/** Wraps the library's random data key. Production has one implementation, {@link HardwareKeys}. */
interface KeyBackend {
    byte[] wrap(byte[] dataKey) throws GeneralSecurityException;
    byte[] unwrap(byte[] wrapped) throws GeneralSecurityException;
}
