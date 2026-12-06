// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Exact process-local preview owner. A stale Activity cannot replace or hide a newer owner. */
final class LocalPreviewOwnership<T> {
    private T owner;

    synchronized boolean attach(T candidate) {
        if (candidate == null || owner != null && owner != candidate) return false;
        owner = candidate; return true;
    }
    synchronized boolean owns(T candidate) { return candidate != null && owner == candidate; }
    synchronized T current() { return owner; }
    synchronized boolean detach(T candidate) {
        if (!owns(candidate)) return false;
        owner = null; return true;
    }
    synchronized void clear() { owner = null; }
}
