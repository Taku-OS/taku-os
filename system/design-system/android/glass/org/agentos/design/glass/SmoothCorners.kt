package org.agentos.design.glass

import android.graphics.Path
import android.graphics.RectF
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Figma corner smoothing: a rounded rectangle whose corners ease into the straight edges (the
 * "squircle" Figma draws for Corner smoothing; Daniel Furse, "Desperately seeking squircles").
 *
 * Each corner is a cubic that leaves the straight edge, a circular arc of the corner radius turning
 * through 90° × (1 − smoothing), and the mirrored cubic into the next edge. Smoothing lengthens the
 * corner along each edge to (1 + smoothing) × radius. Where a side is too short for that, smoothing
 * shrinks, as Figma does without "Preserve smoothing", so a pill or circle stays perfectly round.
 *
 * The geometry is written against [Sink] so it runs on the JVM without android.graphics; [path]
 * draws it into an Android [Path], and the React Native copy (`smoothCorners.ts`) emits the same
 * outline as SVG.
 */
object SmoothCorners {
    /** Receives the outline: one move, then lines, cubics and circular arcs, then close. */
    interface Sink {
        fun moveTo(x: Float, y: Float)
        fun lineTo(x: Float, y: Float)
        fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float)
        /** A circular arc around ([cx], [cy]) from [startDegrees] through [sweepDegrees], clockwise on screen. */
        fun arc(cx: Float, cy: Float, radius: Float, startDegrees: Float, sweepDegrees: Float)
        fun close()
    }

    /** One corner's measurements in px; all four corners of a shape share them. */
    class Corner internal constructor(
        /** The arc's radius: the corner radius, at most half the shorter side. */
        @JvmField val radius: Float,
        /** How far from the corner, along each edge, the curve leaves the straight line. */
        @JvmField val extent: Float,
        @JvmField val a: Float,
        @JvmField val b: Float,
        @JvmField val c: Float,
        @JvmField val d: Float,
        /** The arc's sweep in degrees: 90 without smoothing. */
        @JvmField val arcSweep: Float,
        /** The smoothing actually applied after fitting the shape. */
        @JvmField val smoothing: Float,
    )

    @JvmStatic
    fun corner(width: Float, height: Float, radius: Float, smoothing: Float): Corner {
        val budget = max(min(width, height) / 2.0, 0.0)
        val r = radius.toDouble().coerceIn(0.0, budget)
        if (r <= 0.0) return Corner(0f, 0f, 0f, 0f, 0f, 0f, 90f, 0f)
        val s = smoothing.toDouble().coerceIn(0.0, 1.0).coerceAtMost(budget / r - 1.0).coerceAtLeast(0.0)
        val p = min((1.0 + s) * r, budget)
        val sweep = 90.0 * (1.0 - s)
        val arcSection = sin(Math.toRadians(sweep / 2.0)) * r * sqrt(2.0)
        val alpha = (90.0 - sweep) / 2.0
        val p3ToP4 = r * tan(Math.toRadians(alpha / 2.0))
        val beta = 45.0 * s
        val c = p3ToP4 * cos(Math.toRadians(beta))
        val d = c * tan(Math.toRadians(beta))
        val b = (p - arcSection - c - d) / 3.0
        return Corner(r.toFloat(), p.toFloat(), (2.0 * b).toFloat(), b.toFloat(), c.toFloat(), d.toFloat(), sweep.toFloat(), s.toFloat())
    }

    /** Walks the outline of ([left], [top], [right], [bottom]) clockwise from the top edge. */
    @JvmStatic
    fun outline(left: Float, top: Float, right: Float, bottom: Float, radius: Float, smoothing: Float, sink: Sink) {
        val k = corner(right - left, bottom - top, radius, smoothing)
        if (right <= left || bottom <= top) return
        if (k.radius <= 0f) {
            sink.moveTo(left, top); sink.lineTo(right, top); sink.lineTo(right, bottom); sink.lineTo(left, bottom); sink.close()
            return
        }
        val p = k.extent; val a = k.a; val b = k.b; val c = k.c; val d = k.d; val r = k.radius; val m = k.arcSweep
        sink.moveTo(left + p, top)
        sink.lineTo(right - p, top)
        // Top right.
        sink.cubicTo(right - p + a, top, right - p + a + b, top, right - p + a + b + c, top + d)
        sink.arc(right - r, top + r, r, -45f - m / 2f, m)
        sink.cubicTo(right, top + p - a - b, right, top + p - a, right, top + p)
        sink.lineTo(right, bottom - p)
        // Bottom right.
        sink.cubicTo(right, bottom - p + a, right, bottom - p + a + b, right - d, bottom - p + a + b + c)
        sink.arc(right - r, bottom - r, r, 45f - m / 2f, m)
        sink.cubicTo(right - p + a + b, bottom, right - p + a, bottom, right - p, bottom)
        sink.lineTo(left + p, bottom)
        // Bottom left.
        sink.cubicTo(left + p - a, bottom, left + p - a - b, bottom, left + p - a - b - c, bottom - d)
        sink.arc(left + r, bottom - r, r, 135f - m / 2f, m)
        sink.cubicTo(left, bottom - p + a + b, left, bottom - p + a, left, bottom - p)
        sink.lineTo(left, top + p)
        // Top left.
        sink.cubicTo(left, top + p - a, left, top + p - a - b, left + d, top + p - a - b - c)
        sink.arc(left + r, top + r, r, 225f - m / 2f, m)
        sink.cubicTo(left + p - a - b, top, left + p - a, top, left + p, top)
        sink.close()
    }

    /** Replaces [path] with the smoothed rounded rectangle [rect]. */
    @JvmStatic
    fun path(path: Path, rect: RectF, radius: Float, smoothing: Float): Path {
        path.rewind()
        val oval = RectF()
        outline(rect.left, rect.top, rect.right, rect.bottom, radius, smoothing, object : Sink {
            override fun moveTo(x: Float, y: Float) = path.moveTo(x, y)
            override fun lineTo(x: Float, y: Float) = path.lineTo(x, y)
            override fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = path.cubicTo(x1, y1, x2, y2, x3, y3)
            override fun arc(cx: Float, cy: Float, radius: Float, startDegrees: Float, sweepDegrees: Float) {
                oval.set(cx - radius, cy - radius, cx + radius, cy + radius)
                path.arcTo(oval, startDegrees, sweepDegrees, false)
            }
            override fun close() = path.close()
        })
        return path
    }
}
