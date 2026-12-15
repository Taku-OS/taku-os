// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import java.util.Properties;

/** Build-selected endpoint and Binder identity; never accepts a caller-supplied service or UID. */
final class EffectBridgeProfile {
    static final String PIXEL = "pixel9-framework-v1";
    final String service;
    final int callerUid;
    final boolean framework;
    final String runtimeRoot;
    private EffectBridgeProfile(String service, int callerUid, boolean framework) {
        this.service = service; this.callerUid = callerUid; this.framework = framework;
        runtimeRoot = framework ? "/data/misc/taku-camera-effect" : "/data/local/tmp/taku-camera-effect";
    }
    static EffectBridgeProfile select(String backend) {
        if (backend == null || backend.isEmpty() || "ranchu-v2".equals(backend))
            return new EffectBridgeProfile("android.hardware.camera.provider.ICameraProvider/internal/1", 1000, false);
        if (PIXEL.equals(backend)) return new EffectBridgeProfile("media.camera", 1047, true);
        throw new IllegalArgumentException("Unsupported camera bridge build profile");
    }
    int modelRotation(Properties configuration) {
        String rotation = configuration.getProperty("model_rotation");
        if (rotation == null && framework)
            throw new IllegalArgumentException("Pixel camera requires explicit calibrated model_rotation");
        int value = Integer.parseInt(rotation == null ? "90" : rotation);
        if (value != 0 && value != 90 && value != 180 && value != 270)
            throw new IllegalArgumentException("model_rotation");
        return value;
    }
    int[] cameraRotations(Properties configuration) {
        if (!framework) return new int[0];
        int[] values = new int[2];
        for (int camera = 0; camera < values.length; camera++) {
            String rotation = configuration.getProperty("camera_model_rotation." + camera);
            if (rotation == null) throw new IllegalArgumentException("Pixel camera rotation map is not calibrated");
            int value = Integer.parseInt(rotation);
            if (value != 0 && value != 90 && value != 180 && value != 270)
                throw new IllegalArgumentException("Pixel camera rotation map is invalid");
            values[camera] = value;
        }
        return values;
    }
}
