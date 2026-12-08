/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View

/** Visible camera geometry, distinct from DisplayCutout's padded layout exclusion rectangle. */
internal object IslandCameraGeometry {
    /**
     * Cutout classification and anchor coordinates in the host view's own pixels, shared by the
     * status-bar island ([IslandPresenter]) and keyguard ([IslandStatusView]). [radius] is 0
     * without a centred punch hole; [cameraless] is true beside a notch.
     */
    class Camera(
        val kind: String,
        val x: Int,
        val y: Float,
        val radius: Float,
        val cameraless: Boolean,
        val cutoutLeft: Int,
        val cutoutRight: Int,
    )

    /** Classifies [view]'s top cutout via [IslandCutoutLayout] in [view]'s pixel coordinates. */
    fun classify(view: View, maxDiameter: Float, landscape: Boolean): String {
        val displayCutout = view.rootWindowInsets?.displayCutout
        val cutout = displayCutout?.boundingRectTop ?: Rect()
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val circle = if (!landscape && !cutout.isEmpty) bounds(displayCutout?.cutoutPath, cutout, maxDiameter) else null
        return IslandCutoutLayout.kind(
            view.width,
            cutout.left - location[0], cutout.top - location[1],
            cutout.right - location[0], cutout.bottom - location[1],
            circle != null, maxDiameter.toInt(), landscape,
        )
    }

    /**
     * Classifies [view]'s top cutout via [IslandCutoutLayout], configures the capsule through
     * [configureAndOffset] (which returns the capsule's anchor offset in pixels), and returns the
     * anchor coordinates used identically on both status bar and lock screen. DisplayCutout's top
     * rectangle is a layout exclusion (Pixel 8's 122 px box surrounds a 72.5 px hole), so a center
     * punch hole's radius comes from the cutout path; notches use a cameraless capsule to their
     * right ([notchGap] pixels clear).
     */
    fun locate(
        view: View,
        maxDiameter: Float,
        notchGap: Int,
        landscape: Boolean,
        configureAndOffset: (radius: Float, cameraless: Boolean) -> Int,
    ): Camera {
        val displayCutout = view.rootWindowInsets?.displayCutout
        val cutout = displayCutout?.boundingRectTop ?: Rect()
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val cutLeft = cutout.left - location[0]
        val cutTop = cutout.top - location[1]
        val cutRight = cutout.right - location[0]
        val cutBottom = cutout.bottom - location[1]
        val circle = if (!landscape && !cutout.isEmpty) bounds(displayCutout?.cutoutPath, cutout, maxDiameter) else null
        val kind = IslandCutoutLayout.kind(
            view.width, cutLeft, cutTop, cutRight, cutBottom,
            circle != null, maxDiameter.toInt(), landscape,
        )
        val cameraless = kind == IslandCutoutLayout.NOTCH
        val radius = if (kind == IslandCutoutLayout.CENTER_HOLE)
            circle?.let { maxOf(it.width(), it.height()) / 2f } ?: 0f else 0f
        val y = if (kind == IslandCutoutLayout.CENTER_HOLE)
            circle?.let { it.centerY() - location[1] } ?: (view.height / 2f) else view.height / 2f
        val anchorOffset = configureAndOffset(radius, cameraless)
        val x = IslandCutoutLayout.cameraX(
            kind, view.width, cutLeft, cutRight,
            circle?.let { it.centerX() - location[0] } ?: Float.NaN,
            anchorOffset, notchGap,
        )
        return Camera(kind, x, y, radius, cameraless, cutLeft, cutRight)
    }

    fun bounds(cutoutPath: Path?, topExclusion: Rect, maxDiameter: Float): RectF? {
        if (cutoutPath == null || cutoutPath.isEmpty || topExclusion.isEmpty) return null
        // A display path can contain bottom/side cutouts as well. Only inspect the top one.
        val top = Path().apply { addRect(RectF(topExclusion), Path.Direction.CW) }
        val camera = Path(cutoutPath)
        if (!camera.op(top, Path.Op.INTERSECT)) return null
        val bounds = RectF()
        camera.computeBounds(bounds, true)
        if (bounds.isEmpty || bounds.width() > maxDiameter || bounds.height() > maxDiameter ||
            kotlin.math.abs(bounds.width() - bounds.height()) > 1f) return null
        // Edge-connected notches are not punch holes, even if their bounding box is square.
        if (bounds.top <= 0f) return null
        return bounds
    }
}
