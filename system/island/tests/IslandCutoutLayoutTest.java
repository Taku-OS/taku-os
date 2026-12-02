/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
import com.android.systemui.taku.island.IslandCapsuleGeometry;
import com.android.systemui.taku.island.IslandCutoutLayout;

/** Five status-bar shapes: no cutout, center hole, corner hole, wide notch and landscape. */
public final class IslandCutoutLayoutTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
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

        // Wide notch (emulator "tall" overlay): 360 px wide, edge connected, no round camera.
        String notch = IslandCutoutLayout.kind(bar, 360, 0, 720, 150, false, maxHole, false);
        check(IslandCutoutLayout.NOTCH.equals(notch), "wide center cutout is a notch: " + notch);
        int notchX = IslandCutoutLayout.cameraX(notch, bar, 360, 720, Float.NaN, lead, gap);
        check(notchX - lead >= 720 + gap, "the whole capsule starts right of the notch");
        int budget = IslandCapsuleGeometry.maximumWidth(64, 1016, notchX, lead, 143, 92, 0, 33);
        check(budget == 0 || !IslandCutoutLayout.overlaps(notchX - lead, notchX - lead + budget, 360, 720),
                "the capsule budget beside a notch never reaches under it");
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
            int x = IslandCutoutLayout.cameraX(k, bar, m[0], m[2], m[4] == 1 ? (m[0] + m[2]) / 2f : Float.NaN, lead, gap);
            if (!IslandCutoutLayout.CENTER_HOLE.equals(k)) {
                int width = IslandCapsuleGeometry.maximumWidth(64, 1016, x, lead, 143, 92, 0, 33);
                check(!IslandCutoutLayout.overlaps(x - lead, x - lead + width, m[0], m[2]),
                        "emulator shape " + i + " capsule stays clear of the cutout");
            }
        }

        check(IslandCutoutLayout.NONE.equals(IslandCutoutLayout.kind(0, 489, 0, 591, 136, true, maxHole, false)),
                "an unmeasured bar never anchors to a cutout");
        System.out.println("IslandCutoutLayoutTest: passed");
    }
}
