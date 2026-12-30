// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

/** Lock, call state and exclusivity constrain a new capture only. */
record Gate(boolean policy, boolean controlReady, boolean unlocked, boolean permission,
            boolean idle, boolean normal, boolean alone) {
    boolean safe() {
        return continuing(policy, controlReady, permission) && unlocked && idle && normal && alone;
    }

    static boolean continuing(boolean policy, boolean controlReady, boolean permission) {
        return policy && controlReady && permission;
    }
}
