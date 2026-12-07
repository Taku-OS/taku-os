// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.util.List;

/**
 * Who may use the hardware provider. Agents and ADB (UID 0, 1000, 2000) and platform-signed system
 * components pass directly, as for every other Taku open-access provider. Every other app is decided by
 * the App Permission Center; any error there denies.
 */
public final class AccessGate {
    public static final String SCOPE_CAMERA_READ = "hardware.camera.read";
    public static final String SCOPE_PERIPHERAL_IO = "hardware.peripheral.io";
    public static final String SCOPE_SENSOR_READ = "hardware.sensor.read";
    public static final List<String> SCOPES = List.of(SCOPE_CAMERA_READ, SCOPE_PERIPHERAL_IO, SCOPE_SENSOR_READ);

    /** The App Permission Center's `check` for one app and scope. On device: `content://org.agentos.assistant.permissions`. */
    public interface ScopeCheck {
        boolean allowed(int uid, String scope) throws Exception;
    }

    /** Whether the UID belongs to a platform-signed package. On device: `PackageManager` signature check. */
    public interface PlatformSignature {
        boolean platformSigned(int uid);
    }

    private final ScopeCheck permissions;
    private final PlatformSignature signatures;

    public AccessGate(ScopeCheck permissions, PlatformSignature signatures) {
        this.permissions = permissions;
        this.signatures = signatures;
    }

    /** Passes when the caller holds any of [scopes]; status and the emergency stop accept either hardware scope. */
    public void requireAny(int uid, String... scopes) throws HardwareError {
        HardwareError last = null;
        for (String scope : scopes) {
            try {
                require(uid, scope);
                return;
            } catch (HardwareError denied) {
                last = denied;
            }
        }
        if (last != null) throw last;
    }

    public void require(int uid, String scope) throws HardwareError {
        if (!SCOPES.contains(scope)) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "unknown scope " + scope);
        if (uid == 0 || uid == 1000 || uid == 2000) return;
        if (signatures.platformSigned(uid)) return;
        boolean allowed;
        try {
            allowed = permissions.allowed(uid, scope);
        } catch (Exception failClosed) {
            allowed = false;
        }
        if (!allowed) throw new HardwareError(HardwareError.PERMISSION_DENIED, "uid " + uid + " lacks " + scope);
    }
}
