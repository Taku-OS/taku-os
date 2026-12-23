package org.agentos.design.glass

import android.annotation.TargetApi
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * One Figma GLASS preset. [frost] is the backdrop blur as a CSS radius (σ) and [depth] how far the
 * edge lens reaches inward, both in dp; [refraction], [dispersion] and [lightIntensity] run 0 to 1;
 * [lightAngle] is in degrees, -45 lighting the top-left edge.
 */
class GlassOptics(
    @JvmField val frost: Float,
    @JvmField val refraction: Float,
    @JvmField val depth: Float,
    @JvmField val dispersion: Float,
    @JvmField val lightAngle: Float,
    @JvmField val lightIntensity: Float,
) {
    internal fun key() = floatArrayOf(frost, refraction, depth, dispersion, lightAngle, lightIntensity)
}

/**
 * Liquid glass for an Android view: what is behind the view is blurred ([GlassOptics.frost]), bent
 * at the edge like a thick convex lens ([GlassOptics.refraction] over [GlassOptics.depth], with a
 * colour split of [GlassOptics.dispersion]) and lit along the edge facing the light; a translucent
 * [surface] lies over it and a 1dp [rim] (brighter toward the light, [highlight]) traces the
 * smoothed outline. The shared renderer behind the design system's Kotlin glass and the React
 * Native `TakuGlassView`; it depends on nothing but the platform.
 *
 * **Backdrop.** Before every frame (a pre-draw listener) it records, into its own [RenderNode],
 * everything drawn behind [host] in its window: the backgrounds of the host's ancestors and every
 * sibling drawn before each of them, at their current scroll and transform, never the host or
 * anything drawn above it. Nothing records itself, so glass may sit inside scrolling content, inside
 * other glass, or over other glass. Only the content of the host's own window is reachable: dialogs,
 * popups and sheets in their own window get their backdrop blur from the window
 * ([WindowBackdrop]); views that draw outside the view system (SurfaceView, video) show as empty.
 * [backdropRoot] narrows what is recorded to one subtree; by default it is the window's root view.
 *
 * **Lens.** An AGSL shader (Android 13+). For a pixel at distance `x` inside the edge, within the
 * depth `D`, the backdrop is read from `refraction × D × (1 − √(1 − (1 − x/D)²))` further in along
 * the edge's normal: content is pulled in from inside the shape, compressed at the very edge, as in
 * Figma's GLASS and Apple's Liquid Glass. Red and blue read slightly less and more far
 * (dispersion). Without hardware drawing, or before the first frame, the surface fill and rim
 * stand in.
 *
 * The owner calls [setBounds] when the glass area changes (usually the host's size), draws it from
 * the host's `draw` or background drawable with [draw], and may clip children with [getOutline].
 * Drawing starts the per-frame recording; it stops by itself once the host leaves its window or
 * [inUse] turns false (a background drawable that was replaced), so a discarded glass costs nothing.
 */
class LiquidGlass @JvmOverloads constructor(private val host: View, private val inUse: () -> Boolean = { true }) {
    var optics = GlassOptics(0f, 0f, 0f, 0f, -45f, 0f)
        set(value) { field = value; changed() }
    /** Corner radius in dp; anything over half the shorter side makes a pill or circle. */
    var radius = 0f
        set(value) { field = value; changed() }
    /** Figma corner smoothing, 0 to 1. */
    var smoothing = 0f
        set(value) { field = value; changed() }
    /** The translucent fill over the bent backdrop (ARGB). */
    var surface = 0
        set(value) { field = value; changed() }
    /** The rim, away from the light (ARGB). */
    var rim = 0
        set(value) { field = value; changed() }
    /** The rim and edge light toward the light (ARGB). */
    var highlight = 0
        set(value) { field = value; changed() }
    /** Rim width in dp, drawn inside the outline. */
    var rimWidth = 1f
        set(value) { field = value; changed() }
    /** The subtree the backdrop is recorded from; null for the host's window root. */
    var backdropRoot: View? = null
        set(value) { field = value; host.invalidate() }

    private val bounds = Rect()
    private val shape = Path()
    private val rimPath = Path()
    private val rect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val location = IntArray(2)
    private var node: RenderNode? = null
    private var recordedMargin = 0
    private var effectKey: List<Float>? = null
    private var shapeKey: List<Float>? = null
    private var observer: ViewTreeObserver? = null
    private val preDraw = ViewTreeObserver.OnPreDrawListener { record(); true }

    fun setBounds(left: Int, top: Int, right: Int, bottom: Int) {
        if (bounds.left == left && bounds.top == top && bounds.right == right && bounds.bottom == bottom) return
        bounds.set(left, top, right, bottom)
        // The next recording follows the new size; no extra frame is needed.
        shapeKey = null
    }

    /** The smoothed outline, for clipping the host's children or casting its shadow. */
    fun getOutline(outline: Outline) {
        updateShape()
        if (!shape.isEmpty) outline.setPath(shape)
    }

    fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        listen()
        updateShape()
        val node = node
        if (node != null && canvas.isHardwareAccelerated && node.hasDisplayList() && effectKey != null) {
            val save = canvas.save()
            canvas.clipPath(shape)
            canvas.translate((bounds.left - recordedMargin).toFloat(), (bounds.top - recordedMargin).toFloat())
            canvas.drawRenderNode(node)
            canvas.restoreToCount(save)
        } else {
            fillPaint.color = surface
            canvas.drawPath(shape, fillPaint)
        }
        drawRim(canvas)
    }

    private fun changed() {
        shapeKey = null
        effectKey = null
        host.invalidate()
    }

    private fun listen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !host.isAttachedToWindow) return
        if (observer?.isAlive == true) return
        if (node == null) node = RenderNode("TakuLiquidGlass")
        observer = host.viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
        // Installed while drawing, after this frame's pre-draw: ask for the next frame, whose pre-draw
        // records the backdrop, so a glass on an otherwise idle screen does not wait for input.
        // record() invalidates once more for its first backdrop, then nothing asks for frames.
        host.postInvalidateOnAnimation()
    }

    private fun stop() {
        observer?.let { if (it.isAlive) it.removeOnPreDrawListener(preDraw) }
        observer = null
        node?.discardDisplayList()
        effectKey = null
    }

    private fun density() = host.resources.displayMetrics.density

    private fun cornerPx(width: Float, height: Float) = min(radius * density(), min(width, height) / 2f)

    private fun updateShape() {
        val key = listOf(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), radius, smoothing,
            rimWidth, density())
        if (key == shapeKey) return
        shapeKey = key
        rect.set(bounds)
        val corner = cornerPx(rect.width(), rect.height())
        SmoothCorners.path(shape, rect, corner, smoothing)
        val inset = rimWidth * density() / 2f
        rect.inset(inset, inset)
        SmoothCorners.path(rimPath, rect, max(corner - inset, 0f), smoothing)
        rimPaint.strokeWidth = inset * 2f
        // The rim brightens toward the light and, more faintly, on the opposite edge (Figma's light).
        val angle = Math.toRadians(optics.lightAngle.toDouble())
        val lx = -cos(angle).toFloat(); val ly = sin(angle).toFloat()
        val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
        val reach = hypot(bounds.width().toFloat(), bounds.height().toFloat()) / 2f
        val far = Color.argb((Color.alpha(highlight) * 0.6f).toInt(), Color.red(highlight), Color.green(highlight), Color.blue(highlight))
        rimPaint.shader = LinearGradient(cx + lx * reach, cy + ly * reach, cx - lx * reach, cy - ly * reach,
            intArrayOf(highlight, rim, rim, far), floatArrayOf(0f, 0.4f, 0.6f, 1f), Shader.TileMode.CLAMP)
    }

    private fun drawRim(canvas: Canvas) {
        if (rimWidth <= 0f || (Color.alpha(rim) == 0 && Color.alpha(highlight) == 0)) return
        canvas.drawPath(rimPath, rimPaint)
    }

    /** Records what is behind the host into [node]; runs before every frame the window draws. */
    private fun record() {
        val node = node ?: return
        if (!host.isAttachedToWindow || !inUse()) { stop(); return }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || bounds.isEmpty || !host.isShown) return
        val width = bounds.width(); val height = bounds.height()
        val sigma = optics.frost * density()
        val margin = ceil(3f * sigma).toInt() + 2
        val root = backdropRoot ?: host.rootView
        host.getLocationInWindow(location)
        val hostX = location[0]; val hostY = location[1]
        root.getLocationInWindow(location)
        val hadContent = node.hasDisplayList()
        node.setPosition(0, 0, width + 2 * margin, height + 2 * margin)
        val canvas = node.beginRecording()
        try {
            canvas.translate((margin + location[0] - hostX - bounds.left).toFloat(), (margin + location[1] - hostY - bounds.top).toFloat())
            Backdrop.drawBehind(canvas, host, root)
        } finally {
            node.endRecording()
        }
        recordedMargin = margin
        val effectChanged = updateEffect(node, width.toFloat(), height.toFloat(), margin.toFloat())
        // The host recorded its fallback before the backdrop existed: draw it again, once.
        if (!hadContent || effectChanged) host.invalidate()
    }

    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private fun updateEffect(node: RenderNode, width: Float, height: Float, margin: Float): Boolean {
        val d = density()
        val key = listOf(width, height, margin, radius, d, surface.toFloat(), highlight.toFloat()) + optics.key().toList()
        if (key == effectKey) return false
        val wasSet = effectKey != null
        effectKey = key
        val angle = Math.toRadians(optics.lightAngle.toDouble())
        val lens = RuntimeShader(LENS).apply {
            setFloatUniform("size", width, height)
            setFloatUniform("margin", margin)
            setFloatUniform("radius", cornerPx(width, height))
            setFloatUniform("depth", max(min(optics.depth * d, min(width, height) / 2f), 1f))
            setFloatUniform("refraction", optics.refraction.coerceIn(0f, 1f))
            setFloatUniform("dispersion", optics.dispersion.coerceIn(0f, 1f))
            setFloatUniform("light", -cos(angle).toFloat(), sin(angle).toFloat())
            setFloatUniform("lightIntensity", optics.lightIntensity.coerceIn(0f, 1f))
            setFloatUniform("glowWidth", GLOW_DP * d)
            premultiplied(this, "tint", surface)
            premultiplied(this, "glow", highlight)
        }
        val bend = RenderEffect.createRuntimeShaderEffect(lens, "content")
        val sigma = optics.frost * d
        // RenderEffect takes a blur radius and converts it as σ = 0.57735 r + 0.5.
        node.setRenderEffect(if (sigma < 0.6f) bend else {
            val r = (sigma - 0.5f) / 0.57735f
            RenderEffect.createChainEffect(bend, RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
        })
        return wasSet
    }

    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private fun premultiplied(shader: RuntimeShader, name: String, color: Int) {
        val a = Color.alpha(color) / 255f
        shader.setFloatUniform(name, Color.red(color) / 255f * a, Color.green(color) / 255f * a, Color.blue(color) / 255f * a, a)
    }

    companion object {
        /** How far in from the edge the light glows, dp. */
        private const val GLOW_DP = 6f

        /**
         * The lens over the blurred backdrop. `content` is the backdrop recorded with [margin] px on
         * every side; coordinates are the recording's. The rounded-box distance gives the depth
         * inside the edge and the edge's normal; corner smoothing only changes the clip.
         */
        const val LENS = """
            uniform shader content;
            uniform float2 size;
            uniform float margin;
            uniform float radius;
            uniform float depth;
            uniform float refraction;
            uniform float dispersion;
            uniform float2 light;
            uniform float lightIntensity;
            uniform float glowWidth;
            uniform half4 tint;
            uniform half4 glow;

            float box(float2 p, float2 extent, float r) {
                float2 q = abs(p) - extent + r;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }

            half4 main(float2 coord) {
                float2 extent = size * 0.5;
                float2 p = coord - margin - extent;
                float inside = -box(p, extent, radius);
                float2 e = float2(0.5, 0.0);
                float2 slope = float2(box(p + e.xy, extent, radius) - box(p - e.xy, extent, radius),
                                      box(p + e.yx, extent, radius) - box(p - e.yx, extent, radius));
                float2 normal = slope / max(length(slope), 0.0001);
                half4 color;
                if (inside >= depth || refraction <= 0.0) {
                    color = content.eval(coord);
                } else {
                    float k = 1.0 - clamp(inside / depth, 0.0, 1.0);
                    float bend = refraction * depth * (1.0 - sqrt(max(1.0 - k * k, 0.0)));
                    float2 offset = -normal * bend;
                    float split = dispersion * 0.08;
                    half4 g = content.eval(coord + offset);
                    half4 r = content.eval(coord + offset * (1.0 - split));
                    half4 b = content.eval(coord + offset * (1.0 + split));
                    color = half4(r.r, g.g, b.b, max(g.a, max(r.a, b.a)));
                }
                color = color * (1.0 - tint.a) + tint;
                float facing = dot(normal, light);
                float lit = max(facing, 0.0) + 0.5 * max(-facing, 0.0);
                float amount = lightIntensity * lit * lit * (1.0 - smoothstep(0.0, glowWidth, inside));
                return color * (1.0 - glow.a * half(amount)) + glow * half(amount);
            }
        """
    }
}

/** Records what is drawn behind a view, without the view itself or anything above it. */
internal object Backdrop {
    /**
     * Draws into [canvas] (in [root]'s coordinates) everything [root] draws behind [target]: the
     * backgrounds of [target]'s ancestors below [root] and, at every level, the siblings drawn
     * before the next ancestor, in drawing order. When [target] is not inside [root], all of
     * [root] is behind it.
     */
    fun drawBehind(canvas: Canvas, target: View, root: View) {
        val chain = ArrayList<View>()
        var view: View = target
        while (view !== root) {
            chain.add(view)
            view = view.parent as? View ?: run { root.draw(canvas); return }
        }
        chain.reverse()
        val save = canvas.save()
        try {
            root.background?.draw(canvas)
            var parent = root as? ViewGroup ?: return
            for (next in chain) {
                for (child in drawingOrder(parent)) {
                    if (child === next) break
                    drawChild(canvas, parent, child)
                }
                if (next === target) return
                transform(canvas, parent, next)
                next.background?.draw(canvas)
                parent = next as? ViewGroup ?: return
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }

    /** Children in the order the parent draws them: its drawing order, then by elevation. */
    private fun drawingOrder(parent: ViewGroup): List<View> {
        val children = (0 until parent.childCount).map { parent.getChildAt(parent.getChildDrawingOrder(it)) }
        return if (children.any { it.z != 0f }) children.sortedBy { it.z } else children
    }

    private fun drawChild(canvas: Canvas, parent: ViewGroup, child: View) {
        if (child.visibility != View.VISIBLE || child.alpha <= 0f || child.width <= 0 || child.height <= 0) return
        val save = canvas.save()
        transform(canvas, parent, child)
        if (child.alpha < 1f) canvas.saveLayerAlpha(0f, 0f, child.width.toFloat(), child.height.toFloat(), (child.alpha * 255f).toInt())
        child.draw(canvas)
        canvas.restoreToCount(save)
    }

    private fun transform(canvas: Canvas, parent: ViewGroup, child: View) {
        canvas.translate((child.left - parent.scrollX).toFloat(), (child.top - parent.scrollY).toFloat())
        if (!child.matrix.isIdentity) canvas.concat(child.matrix)
    }
}

/**
 * Backdrop blur for glass in its own window (dialogs, sheets, popups): the window blurs what is
 * behind it, since its content cannot be read. [cornerPx] rounds the blurred region; pass the card's
 * corner radius × (1 + smoothing) so the blur stays inside the smoothed outline.
 */
object WindowBackdrop {
    /** Blurs behind [window]'s background (σ [sigmaPx]) inside a rounded rectangle of [cornerPx]. */
    @JvmStatic
    fun background(window: Window, sigmaPx: Float, cornerPx: Float) {
        val manager = window.context.getSystemService(WindowManager::class.java)
        window.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply { setColor(0); cornerRadius = cornerPx })
        // The blur outline has a larger radius than the smoothed card. Material dialogs clip
        // their content to it by default, cutting the glass rim off at all four corners.
        window.setClipToOutline(false)
        if (sigmaPx > 0f && manager?.isCrossWindowBlurEnabled == true) window.setBackgroundBlurRadius(radius(sigmaPx))
    }

    /** Blurs everything behind the window containing [view] (σ [sigmaPx]); 0 turns it off. */
    @JvmStatic
    fun behind(view: View, sigmaPx: Float) {
        val root = view.rootView
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return
        val manager = view.context.getSystemService(WindowManager::class.java) ?: return
        val on = sigmaPx > 0f && manager.isCrossWindowBlurEnabled
        val radius = if (on) radius(sigmaPx) else 0
        val flags = if (on) params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            else params.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
        if (params.blurBehindRadius == radius && params.flags == flags) return
        params.flags = flags
        params.blurBehindRadius = radius
        runCatching { manager.updateViewLayout(root, params) }
    }

    /** Window blur radii are Gaussian radii: σ = 0.57735 r + 0.5. */
    private fun radius(sigmaPx: Float) = max(0f, (sigmaPx - 0.5f) / 0.57735f).toInt()
}
