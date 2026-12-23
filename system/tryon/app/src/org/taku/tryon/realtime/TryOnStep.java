// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

/** One explicit action per state. Nothing here invokes the camera or a provider. */
enum TryOnStep {
    ACTIVE("Stop preview"), CLOSING("Stop"), EMPTY("Start 60s preview"), LOADING("Preparing image…"),
    REPLACE("Choose another image"), KEY("Add provider key"), CAMERA("Allow camera access"),
    OVERLAY("Allow display over other apps"), START("Start 60s preview"), RETRY("Retry 60s preview");

    final String button;
    TryOnStep(String button) { this.button = button; }

    static TryOnStep next(boolean active, boolean busy, boolean selected, boolean loading,
                          boolean readable, boolean key, boolean camera, boolean overlay, boolean retry) {
        if (active) return ACTIVE;
        if (busy) return CLOSING;
        if (!selected) return EMPTY;
        if (loading) return LOADING;
        if (!readable) return REPLACE;
        if (!key) return KEY;
        if (!camera) return CAMERA;
        if (!overlay) return OVERLAY;
        return retry ? RETRY : START;
    }
}
