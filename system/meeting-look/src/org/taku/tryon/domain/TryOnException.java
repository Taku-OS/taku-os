// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

/** App-level failure that can be represented without exposing provider implementation details. */
public final class TryOnException extends Exception {
    public final String code;
    public final boolean retryable;

    public TryOnException(String code, String message) {
        this(code, message, false);
    }

    public TryOnException(String code, String message, boolean retryable) {
        super(message);
        this.code = Asset.required(code, "code");
        this.retryable = retryable;
    }
}
