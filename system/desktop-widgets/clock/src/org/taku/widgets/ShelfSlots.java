package org.taku.widgets;

import java.util.List;

/** All shelf writers resolve duplicates, replacement and stale menu selections under the store lock. */
final class ShelfSlots {
    static final int COUNT = 9;

    static int target(List<String> slots, String id, int requested, String expectedId) {
        if (requested < -1 || requested >= COUNT) throw new IllegalArgumentException("INVALID_SLOT");
        int existing = slots.indexOf(id);
        if (existing >= 0) return existing;
        int target = requested == -1 ? slots.indexOf("") : requested;
        if (target < 0) throw new IllegalStateException("SHELF_FULL");
        check(slots, target, expectedId);
        return target;
    }

    static void check(List<String> slots, int index, String expectedId) {
        if (index < 0 || index >= COUNT) throw new IllegalArgumentException("INVALID_SLOT");
        if (expectedId != null && !expectedId.equals(slots.get(index))) throw new IllegalStateException("SHELF_CHANGED");
    }

    private ShelfSlots() {}
}
