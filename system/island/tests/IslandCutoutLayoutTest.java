/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
import com.android.systemui.taku.island.IslandCapsuleGeometry;
import com.android.systemui.taku.island.IslandCutoutLayout;

/**
 * Five status-bar shapes (no cutout, center hole, corner hole, notch and landscape) and the
 * emulator's measured cutouts: each is classified and its capsule laid out visibly and clear.
 */
public final class IslandCutoutLayoutTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    /** 420 dpi on a bar at least 32 dp tall; IslandPresenter's dp(8) notch gap and dp(12) side gap. */
    private static final float UNIT = 2.625f;
    private static final int LEFT = 64, CLOCK = 143, END = 92, GAP = 31, NOTCH_GAP = 21;

    /**
     * Lays the capsule out as IslandPresenter does for {@code kind} and checks that it is visible
     * (budget at least the smallest drawable capsule), clear of the cutout unless it wraps a center
     * hole, inside the space left by the clock and the fixed end icons, and that the centered slot
     * it reserves still leaves both status-bar sides their room.
     */
    private static void placed(String name, String kind, int bar, int cutLeft, int cutRight, float cameraCenter) {
        boolean cameraless = IslandCutoutLayout.NOTCH.equals(kind);
        float r = IslandCutoutLayout.CENTER_HOLE.equals(kind) ? 26f : 12 * UNIT;
        int anchor = (int) IslandCapsuleGeometry.anchorOffset(UNIT, r, cameraless);
        int x = IslandCutoutLayout.cameraX(kind, bar, cutLeft, cutRight, cameraCenter, anchor, NOTCH_GAP);
        int right = bar - LEFT, side = Math.max(CLOCK, END) + GAP;
        int budget = IslandCutoutLayout.clampWidth(
                kind, x - anchor,
                IslandCapsuleGeometry.maximumWidth(LEFT, right, x, anchor, CLOCK, END, 0, GAP),
                cutLeft, cutRight, NOTCH_GAP);
        int base = (int) Math.ceil(IslandCapsuleGeometry.minimumEnd(UNIT, r, cameraless));
        check(budget >= base, name + ": capsule must be visible, budget " + budget + " < " + base);
        int start = x - anchor;
        for (int width : new int[] {base, budget}) {
            if (!IslandCutoutLayout.CENTER_HOLE.equals(kind)) {
                check(!IslandCutoutLayout.overlaps(start, start + width, cutLeft, cutRight),
                        name + ": " + width + " px capsule at " + start + " covers the cutout");
            }
            check(start >= LEFT + side && start + width <= right - side,
                    name + ": " + width + " px capsule at " + start + " crosses the clock or end icons");
            int slot = Math.max(IslandCapsuleGeometry.reservationWidth(LEFT, right, x, anchor, width), cutRight - cutLeft);
            check((right - LEFT - slot) / 2 >= side, name + ": reserved " + slot + " px squeezes the status bar sides");
        }
        if (cameraless) {
            check(IslandCapsuleGeometry.pillStart(UNIT, r, true) == base, name + ": the pill continues the disc");
        }
    }

    public static void main(String[] args) {
        int bar = 1080, maxHole = 168, lead = 143, gap = 21;
        // Pixel 9 class: 1080 px bar, punch hole exclusion 102 x 136 centred at 540.
        String center = IslandCutoutLayout.kind(bar, 489, 0, 591, 136, true, maxHole, false);
        check(IslandCutoutLayout.CENTER_HOLE.equals(center), "visible round camera is a center hole: " + center);
        check(IslandCutoutLayout.cameraX(center, bar, 489, 591, 540.5f, lead, gap) == 541,
                "a center hole anchors on the painted camera, not the padded box");
        check(IslandCutoutLayout.cameraX(center, bar, 489, 591, Float.NaN, lead, gap) == 540,
                "a missing camera path falls back to the exclusion box center");
        check(IslandCutoutLayout.CENTER_HOLE.equals(IslandCutoutLayout.kind(bar, 489, 0, 591, 136, false, maxHole, false)),
                "a hole-sized box without a path is still a hole");

        // No cutout (emulator "none" overlay, many tablets).
        String none = IslandCutoutLayout.kind(bar, 0, 0, 0, 0, false, maxHole, false);
        check(IslandCutoutLayout.NONE.equals(none), "empty box is none");
        check(IslandCutoutLayout.cameraX(none, bar, 0, 0, Float.NaN, lead, gap) == 540, "none centers on the bar");

        // Top-left punch hole (emulator "corner" overlay): the capsule centers and stays clear of it.
        String corner = IslandCutoutLayout.kind(bar, 40, 0, 150, 120, true, maxHole, false);
        check(IslandCutoutLayout.CORNER_HOLE.equals(corner), "off-center hole is a corner hole: " + corner);
        int cornerX = IslandCutoutLayout.cameraX(corner, bar, 40, 150, 95f, lead, gap);
        check(cornerX == 540, "corner hole keeps the capsule centered");
        check(!IslandCutoutLayout.overlaps(cornerX - lead, cornerX - lead + 430, 40, 150),
                "a centered 430 px capsule never covers a top-left hole");
        // Top-right corner hole (mirrored fixture and an inward right hole): rightward growth is clamped.
        String rightCorner = IslandCutoutLayout.kind(bar, 930, 0, 1040, 120, true, maxHole, false);
        check(IslandCutoutLayout.CORNER_HOLE.equals(rightCorner), "right off-center hole is a corner hole");
        int rightCornerX = IslandCutoutLayout.cameraX(rightCorner, bar, 930, 1040, 985f, lead, gap);
        check(rightCornerX == 540, "right corner hole keeps the capsule centered");
        int rightStart = rightCornerX - lead;
        int clampedRight = IslandCutoutLayout.clampWidth(rightCorner, rightStart, 600, 930, 1040, gap);
        check(rightStart + clampedRight <= 930 - gap, "clamped pill stops before top-right hole");
        check(!IslandCutoutLayout.overlaps(rightStart, rightStart + clampedRight, 930, 1040),
                "a long pill never grows into a top-right hole");
        int tightRight = IslandCutoutLayout.clampWidth(rightCorner, rightStart, 600, 760, 880, gap);
        check(tightRight == 760 - gap - rightStart, "inward right hole bounds capsule width tightly");
        check(!IslandCutoutLayout.overlaps(rightStart, rightStart + tightRight, 760, 880),
                "tight right hole stays clear");

        // Wide notch (emulator "tall" overlay): 360 px wide, edge connected, no round camera.
        String notch = IslandCutoutLayout.kind(bar, 360, 0, 720, 150, false, maxHole, false);
        check(IslandCutoutLayout.NOTCH.equals(notch), "wide center cutout is a notch: " + notch);
        int notchX = IslandCutoutLayout.cameraX(notch, bar, 360, 720, Float.NaN, lead, gap);
        check(notchX - lead >= 720 + gap, "the whole capsule starts right of the notch");
        // A notch-shaped box (too wide for a hole) is never wrapped even if a path intersects it.
        check(IslandCutoutLayout.NOTCH.equals(IslandCutoutLayout.kind(bar, 300, 0, 780, 120, false, maxHole, false)),
                "boxes wider than a hole are notches");
        // Narrow but very wide-for-height (waterdrop/teardrop) shapes are notches too.
        check(IslandCutoutLayout.NOTCH.equals(IslandCutoutLayout.kind(bar, 470, 0, 610, 60, false, maxHole, false)),
                "a short wide drop is a notch");

        // Landscape: whatever the top box says, the capsule centers and cards stay closed.
        String landscape = IslandCutoutLayout.kind(2424, 0, 0, 0, 0, false, maxHole, true);
        check(IslandCutoutLayout.LANDSCAPE.equals(landscape), "landscape wins");
        check(IslandCutoutLayout.cameraX(landscape, 2424, 0, 0, Float.NaN, lead, gap) == 1212, "landscape centers");
        check(IslandCutoutLayout.LANDSCAPE.equals(IslandCutoutLayout.kind(2424, 1160, 0, 1264, 136, true, maxHole, true)),
                "a reverse-landscape top cutout is still landscape");

        // Exact top bounds read on the API 36 arm64 emulator at 1080x2424 / 420 dpi (64 dp = 168 px).
        int[][] measured = {
            {485, 0, 595, 142, 1}, // Pixel 9 profile built-in punch hole, round camera path
            {954, 0, 1080, 126, 0}, // cutout.emulation.corner (top right)
            {0, 0, 136, 136, 1},    // cutout.emulation.hole (top left)
            {414, 0, 666, 126, 0},  // cutout.emulation.tall
            {351, 0, 729, 84, 0},   // cutout.emulation.double (top part)
        };
        String[] expected = {IslandCutoutLayout.CENTER_HOLE, IslandCutoutLayout.CORNER_HOLE,
            IslandCutoutLayout.CORNER_HOLE, IslandCutoutLayout.NOTCH, IslandCutoutLayout.NOTCH};
        for (int i = 0; i < measured.length; i++) {
            int[] m = measured[i];
            String k = IslandCutoutLayout.kind(bar, m[0], m[1], m[2], m[3], m[4] == 1, maxHole, false);
            check(expected[i].equals(k), "emulator shape " + i + " is " + k);
            placed("emulator shape " + i, k, bar, m[0], m[2], m[4] == 1 ? (m[0] + m[2]) / 2f : Float.NaN);
        }

        // Every shape, laid out the way IslandPresenter does it, is visible and clear.
        placed("no cutout", none, bar, 0, 0, Float.NaN);
        placed("center hole", center, bar, 489, 591, 540.5f);
        placed("top-left hole", corner, bar, 40, 150, 95f);
        placed("top-right hole", rightCorner, bar, 930, 1040, 985f);
        placed("wide notch", notch, bar, 360, 720, Float.NaN);
        placed("landscape", landscape, 2424, 0, 0, Float.NaN);
        // Lock -> unlock parity on a notched device: both IslandStatusView (keyguard) and
        // IslandPresenter (status bar) share IslandCameraGeometry.locate -> IslandCutoutLayout
        // and place the cameraless capsule strictly to the right of the notch.
        float rNotch = 12 * UNIT;
        int notchAnchor = (int) IslandCapsuleGeometry.anchorOffset(UNIT, rNotch, true);
        int notchBase = (int) Math.ceil(IslandCapsuleGeometry.minimumEnd(UNIT, rNotch, true));
        int sharedX = IslandCutoutLayout.cameraX(notch, bar, 360, 720, Float.NaN, notchAnchor, NOTCH_GAP);
        int keyguardStart = sharedX - notchAnchor;
        int statusBarStart = sharedX - notchAnchor;
        int keyguardBudget = IslandCutoutLayout.clampWidth(notch, keyguardStart, bar - keyguardStart, 360, 720, NOTCH_GAP);
        int statusBarBudget = IslandCutoutLayout.clampWidth(
                notch, statusBarStart,
                IslandCapsuleGeometry.maximumWidth(LEFT, bar - LEFT, sharedX, notchAnchor, CLOCK, END, 0, GAP),
                360, 720, NOTCH_GAP);
        check(keyguardStart == statusBarStart && keyguardStart >= 720 + NOTCH_GAP,
                "keyguard and status bar anchor identically right of notch");
        check(keyguardBudget >= notchBase && statusBarBudget >= notchBase,
                "cameraless capsule fits on both keyguard and status bar beside notch");
        check(!IslandCutoutLayout.overlaps(keyguardStart, keyguardStart + notchBase, 360, 720)
                && !IslandCutoutLayout.overlaps(statusBarStart, statusBarStart + statusBarBudget, 360, 720),
                "neither keyguard nor status-bar bounds overlap the notch across lock -> unlock");
        // The emulator's tall and double notches are too wide for the design camera beside them;
        // only the cameraless capsule fits, so a notch must never fall back to it.
        for (int[] n : new int[][] {{414, 666}, {351, 729}, {360, 720}}) {
            float r = 12 * UNIT;
            int anchor = (int) IslandCapsuleGeometry.anchorOffset(UNIT, r, false);
            int x = IslandCutoutLayout.cameraX(IslandCutoutLayout.NOTCH, bar, n[0], n[1], Float.NaN, anchor, NOTCH_GAP);
            check(IslandCapsuleGeometry.maximumWidth(LEFT, bar - LEFT, x, anchor, CLOCK, END, 0, GAP)
                    < Math.ceil(IslandCapsuleGeometry.minimumEnd(UNIT, r, false)),
                    "the design camera does not fit beside notch " + n[0] + "-" + n[1] + "; the test would not cover the fix");
        }

        check(IslandCutoutLayout.NONE.equals(IslandCutoutLayout.kind(0, 489, 0, 591, 136, true, maxHole, false)),
                "an unmeasured bar never anchors to a cutout");
        System.out.println("IslandCutoutLayoutTest: passed");
    }
}
