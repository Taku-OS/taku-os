// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

/** Messages must be safe for display: never contain credentials or raw upstream bodies. */
public final class GatewayException extends Exception {
    public final String code;
    /** True only when the provider definitively rejected the submission before accepting a job. */
    public final boolean definitiveRejection;

    public GatewayException(String code, String message, boolean definitiveRejection) {
        super(message);
        this.code = Asset.required(code, "code");
        this.definitiveRejection = definitiveRejection;
    }
}
