// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

/** A refusal or failure with a stable code from the open-access contract (contract/open-access.schema.json). */
public final class HardwareError extends Exception {
    private static final long serialVersionUID = 1L;

    public static final String PERMISSION_DENIED = "PERMISSION_DENIED";
    public static final String DEVICE_LOCKED = "DEVICE_LOCKED";
    public static final String CONFIRMATION_REQUIRED = "CONFIRMATION_REQUIRED";
    public static final String RESOURCE_BUSY = "RESOURCE_BUSY";
    public static final String LEASE_NOT_FOUND = "LEASE_NOT_FOUND";
    public static final String LEASE_EXPIRED = "LEASE_EXPIRED";
    public static final String ESTOP_ACTIVE = "ESTOP_ACTIVE";
    public static final String DEVICE_NOT_FOUND = "DEVICE_NOT_FOUND";
    public static final String UNSUPPORTED_DEVICE = "UNSUPPORTED_DEVICE";
    public static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";
    public static final String CAMERA_UNAVAILABLE = "CAMERA_UNAVAILABLE";
    public static final String IO_ERROR = "IO_ERROR";

    public final String code;

    public HardwareError(String code, String message) {
        super(code + ": " + message);
        this.code = code;
    }
}
