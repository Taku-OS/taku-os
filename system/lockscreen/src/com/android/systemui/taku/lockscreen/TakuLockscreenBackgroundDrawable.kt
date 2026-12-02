package com.android.systemui.taku.lockscreen

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import java.util.concurrent.Executor
import java.io.IOException

/**
 * The lock screen's background layer (Figma 979:430 and 979:451), drawn above the wallpaper window:
 *
 * - the lock wallpaper again, blurred 24 dp, under a `rgba(0,0,0,0.48)` → `rgba(0,0,0,0.08)` gradient;
 * - a 176 dp bottom bar blurred a further 12 dp with the "Taku · Edge Refraction" shader
 *   (dispersion 0.4, flare 0.4), ported line for line from the Figma WGSL to AGSL.
 *
 * It is the keyguard root's background drawable, not a child view: the keyguard's burn-in logic moves
 * the large clock down by however far the highest visible child starts above the status-bar inset
 * (`AodBurnInViewModel`: `max(topInset - minViewY, burnIn)`), and a full-screen child at y = 0 would
 * always trigger that.
 *
 * The wallpaper is static, so its blurred copy is a set of render nodes rebuilt only when the wallpaper
 * or the bounds change. A live wallpaper has no bitmap: then only the gradient is drawn over it.
 *
 * [style] selects the layer: the lock screen's page ([Style.LOCK_SCREEN]) or the bouncer's lighter
 * one ([Style.BOUNCER]: the same wallpaper, less blur, a flat dark overlay and no bottom bar).
 */
class TakuLockscreenBackgroundDrawable(
    context: Context,
    private val userId: () -> Int,
    private val background: Executor,
    private val style: Style = Style.LOCK_SCREEN,
) : Drawable() {
    /** Blur radius, the overlay gradient (top to bottom) and whether the refracted bottom bar is drawn. */
    data class Style(val blurDp: Float, val overlayTop: Int, val overlayBottom: Int, val bar: Boolean) {
        companion object {
            val LOCK_SCREEN = Style(PAGE_BLUR_DP, OVERLAY_TOP, OVERLAY_BOTTOM, bar = true)
            /**
             * The unlock screen, as on an iPhone: the lock screen's own wallpaper, sharp, under a subtle
             * flat black overlay. No blur: the glass keys blur and refract what is behind each of them.
             */
            val BOUNCER = Style(0f, Color.argb(BOUNCER_DIM, 0f, 0f, 0f), Color.argb(BOUNCER_DIM, 0f, 0f, 0f), bar = false)
        }
    }
    private val metrics = context.resources.displayMetrics
    private val wallpaperManager: WallpaperManager? = context.getSystemService(WallpaperManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gradientPaint = Paint()

    /** Blurred wallpaper. */
    private val blurred = RenderNode("TakuLockscreenBlur")
    /** Blurred wallpaper plus the gradient: the whole page. */
    private val page = RenderNode("TakuLockscreenPage")
    /** The bottom slice of [page], blurred again and refracted. */
    private val bar = RenderNode("TakuLockscreenBar")

    private var wallpaper: Bitmap? = null
    private var dirty = true
    private var generation = 0
    private var attached = false
    private var opacity = 255
    private var slideOffset = 0f
    private var beneath: Bitmap? = null
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { setStyle(Paint.Style.STROKE) }
    /** The bar's blur and refraction for the size it was made for; re-recording during a slide reuses it. */
    private var barEffectSize = 0L
    private var dirtyEffect = true

    private val colorsListener = WallpaperManager.OnColorsChangedListener { _: WallpaperColors?, which: Int ->
        if (which and (WallpaperManager.FLAG_LOCK or WallpaperManager.FLAG_SYSTEM) != 0) reload()
    }

    /** Starts following the wallpaper; call when the keyguard root is bound. */
    fun attach() {
        if (attached) return
        attached = true
        wallpaperManager?.addOnColorsChangedListener(colorsListener, main)
        reload()
    }

    fun detach() {
        if (!attached) return
        attached = false
        wallpaperManager?.removeOnColorsChangedListener(colorsListener)
        generation++
        wallpaper = null
        source = null
        bar.discardDisplayList()
        page.discardDisplayList()
        blurred.discardDisplayList()
        dirty = true
    }

    override fun onBoundsChange(bounds: Rect) {
        gradientPaint.shader = LinearGradient(0f, 0f, 0f, bounds.height().toFloat(), style.overlayTop, style.overlayBottom,
            Shader.TileMode.CLAMP)
        dirty = true
    }

    /**
     * Where the picture comes from, for `cmd statusbar lockscreen state` → `wallpaper.source`; null
     * until the first load finishes or when nothing could be read. Main thread.
     */
    var source: Source? = null
        private set

    /**
     * The lock screen's own picture, independent of Taku Home's background:
     * - [LOCK]: a wallpaper the user set for the lock screen only (`WallpaperManager.FLAG_LOCK`);
     * - [SHARED]: one static wallpaper the user set for Home and the lock screen together (the lock
     *   screen then has none of its own and mirrors the system wallpaper);
     * - [DEFAULT]: neither, so the Taku default lock wallpaper (`ro.config.lock_wallpaper`, the
     *   Figma 979:429 fill), not the framework's default system wallpaper;
     * - [LIVE]: a live wallpaper, drawn by its service under the overlay; no bitmap.
     */
    enum class Source(val id: String) { LOCK("lock"), SHARED("shared"), DEFAULT("default"), LIVE("live") }

    /** Reads the lock wallpaper ([Source]) off the main thread. */
    fun reload() {
        val manager = wallpaperManager ?: return
        val ticket = ++generation
        val user = userId()
        background.execute {
            val loaded = try {
                loadWallpaper(manager, user)
            } catch (error: IOException) {
                Log.w(TAG, "Lock wallpaper could not be decoded", error)
                null
            } catch (error: RuntimeException) {
                Log.w(TAG, "Lock wallpaper unavailable", error)
                null
            }
            main.post {
                if (ticket != generation) return@post
                wallpaper = loaded?.second
                source = loaded?.first
                dirty = true
                invalidateSelf()
            }
        }
    }

    private fun loadWallpaper(manager: WallpaperManager, user: Int): Pair<Source, Bitmap?> {
        // WallpaperManager's bitmap cache is shared with ImageWallpaper. Its renderer can recycle
        // that bitmap while our RenderNode still references it, aborting SystemUI in native code.
        // Decode our own pixels from a descriptor instead; never recycle them while RenderThread
        // may still hold a display list from the previous frame. Normal GC owns their lifetime.
        for ((which, kind) in listOf(WallpaperManager.FLAG_LOCK to Source.LOCK, WallpaperManager.FLAG_SYSTEM to Source.SHARED)) {
            // A live wallpaper the lock screen shows must not be covered by a static picture.
            if (manager.getWallpaperInfo(which, user) != null) return Source.LIVE to null
            manager.getWallpaperFile(which, user)?.use { file ->
                return kind to BitmapFactory.decodeFileDescriptor(file.fileDescriptor)
            }
        }
        // Nothing set by the user: the Taku default lock wallpaper. With FLAG_LOCK this API opens
        // ro.config.lock_wallpaper (the framework default only if that is missing) and decodes fresh
        // pixels, outside the shared cache.
        val default = manager.getBuiltInDrawable(0, 0, false, 0.5f, 0.5f, WallpaperManager.FLAG_LOCK)
        return Source.DEFAULT to (default as? BitmapDrawable)?.bitmap
    }

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        if (bounds.isEmpty || opacity == 0) return
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        if (!canvas.isHardwareAccelerated) {
            gradientPaint.alpha = opacity
            canvas.drawRect(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat(), gradientPaint)
        } else {
            // HWUI discards external display lists when the window sleeps or trims resources.
            // Bounds and wallpaper can be unchanged, so dirty alone cannot detect that loss.
            if (dirty || !page.hasDisplayList() || !bar.hasDisplayList() && style.bar ||
                !blurred.hasDisplayList()) rebuild()
            val alpha = opacity / 255f
            page.setAlpha(alpha)
            bar.setAlpha(alpha)
            // One full-page output tree. Drawing page both here and again as a descendant
            // of a filtered bar makes HWUI reuse/cull its layer at the bar's smaller bounds.
            // That used to drop the main wallpaper and its dark gradient entirely.
            canvas.drawRenderNode(if (style.bar) bar else page)
            if (style.bar && slideOffset > 0f) drawRim(canvas)
        }
        canvas.restore()
    }

    /**
     * The unlock slide ([TakuUnlockSlideSection]) lifted the layer by [offset] px, and [beneath] (Taku
     * Home's background, screen-sized) shows under it. The bottom band becomes Liquid Glass: slightly
     * translucent, refracting what is underneath through the same blur and edge refraction as the bar,
     * with a light rim along the rounded bottom edge. Main thread.
     */
    fun setSlide(offset: Float, beneath: Bitmap?) {
        if (offset == slideOffset && beneath === this.beneath) return
        slideOffset = offset
        this.beneath = beneath
        if (!dirty) recordBar()
        invalidateSelf()
    }

    /** How much of what is under the layer shows through the band: 0 at rest, [GLASS_SEE_THROUGH] once lifted. */
    private fun seeThrough(): Float =
        if (beneath == null) 0f else GLASS_SEE_THROUGH * (slideOffset / dp(BAR_HEIGHT_DP)).coerceIn(0f, 1f)

    /** A light rim on the layer's rounded edge, brightest at the bottom, fading in as the layer lifts. */
    private fun drawRim(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val stroke = dp(RIM_DP)
        val lift = (slideOffset / dp(BAR_HEIGHT_DP)).coerceIn(0f, 1f) * (opacity / 255f)
        rimPaint.strokeWidth = stroke
        rimPaint.shader = LinearGradient(0f, h - barHeight(), 0f, h,
            Color.argb(0f, 1f, 1f, 1f), Color.argb(RIM_ALPHA * lift, 1f, 1f, 1f), Shader.TileMode.CLAMP)
        val radius = dp(TakuUnlockSlideSection.CORNER_DP)
        canvas.drawRoundRect(stroke / 2f, stroke / 2f, w - stroke / 2f, h - stroke / 2f,
            radius - stroke / 2f, radius - stroke / 2f, rimPaint)
    }

    /** The always-on display stays black: the section sets 1 − doze amount. */
    override fun setAlpha(alpha: Int) {
        if (opacity == alpha) return
        opacity = alpha
        invalidateSelf()
    }

    override fun getAlpha(): Int = opacity

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun rebuild() {
        dirty = false
        dirtyEffect = true
        val w = bounds.width()
        val h = bounds.height()

        blurred.setPosition(0, 0, w, h)
        blurred.setRenderEffect(
            if (style.blurDp > 0f) TakuProgressiveBlur.effect(w, h, dp(style.blurDp))
            else null
        )
        blurred.beginRecording().also { recording ->
            wallpaper?.let { recording.drawBitmap(it, centerCrop(it, w, h), bitmapPaint) }
        }
        blurred.endRecording()

        page.setPosition(0, 0, w, h)
        page.beginRecording().also { recording ->
            recording.drawRenderNode(blurred)
            gradientPaint.alpha = 255
            recording.drawRect(0f, 0f, w.toFloat(), h.toFloat(), gradientPaint)
        }
        page.endRecording()

        recordBar()
    }

    /** Independent full-page recording: never reuse [page] inside a second filtered tree. */
    private fun recordBar() {
        if (!style.bar || bounds.isEmpty) return
        val w = bounds.width()
        val h = bounds.height()
        val top = h - barHeight()
        bar.setPosition(0, 0, w, h)
        val size = (w.toLong() shl 32) or h.toLong()
        if (size != barEffectSize || dirtyEffect) {
            val bandEffect = barEffect(w, h, dp(BAR_BLUR_DP), top.toFloat(), barHeight().toFloat())
            bar.setRenderEffect(if (style.blurDp > 0f) RenderEffect.createChainEffect(bandEffect,
                TakuProgressiveBlur.effect(w, h, dp(style.blurDp))) else bandEffect)
            barEffectSize = size
            dirtyEffect = false
        }
        fun paintPage(recording: Canvas) {
            wallpaper?.let { recording.drawBitmap(it, centerCrop(it, w, h), bitmapPaint) }
            gradientPaint.alpha = 255
            recording.drawRect(0f, 0f, w.toFloat(), h.toFloat(), gradientPaint)
        }
        val see = seeThrough()
        val under = beneath
        bar.beginRecording(w, h).also { recording ->
            if (see > 0f && under != null) {
                recording.save()
                recording.clipRect(0, 0, w, top)
                paintPage(recording)
                recording.restore()
                recording.save()
                recording.clipRect(0, top, w, h)
                recording.save()
                recording.translate(0f, slideOffset)
                recording.drawBitmap(under, centerCrop(under, w, h), bitmapPaint)
                recording.restore()
                recording.saveLayerAlpha(0f, top.toFloat(), w.toFloat(), h.toFloat(), ((1f-see)*255).toInt())
                paintPage(recording)
                recording.restore()
                recording.restore()
            } else paintPage(recording)
        }
        bar.endRecording()
    }

    /**
     * The page as last recorded (blurred wallpaper and overlay), for glass controls that refract what
     * is behind them; null before the first hardware draw or without a static wallpaper.
     */
    fun backdrop(): RenderNode? = page.takeIf { !dirty && wallpaper != null && page.hasDisplayList() }

    private fun centerCrop(bitmap: Bitmap, width: Int, height: Int): Matrix {
        val scale = maxOf(width / bitmap.width.toFloat(), height / bitmap.height.toFloat())
        return Matrix().apply {
            setScale(scale, scale)
            postTranslate((width - bitmap.width * scale) / 2f, (height - bitmap.height * scale) / 2f)
        }
    }

    private fun barHeight() = dp(BAR_HEIGHT_DP).toInt().coerceAtMost(bounds.height())

    private fun dp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, metrics)

    companion object {
        private const val TAG = "TakuLockscreenBg"
        private val OVERLAY_TOP = Color.argb(0.48f, 0f, 0f, 0f)
        private val OVERLAY_BOTTOM = Color.argb(0.08f, 0f, 0f, 0f)
        const val PAGE_BLUR_DP = 24f
        /** The unlock screen's black overlay. */
        const val BOUNCER_DIM = 0.25f
        const val BAR_BLUR_DP = 12f
        const val BAR_HEIGHT_DP = 176f
        const val DISPERSION = 0.4f
        const val FLARE = 0.4f
        /** While lifted, the band shows 30 % of what is underneath through the glass. */
        const val GLASS_SEE_THROUGH = 0.3f
        const val RIM_DP = 1.5f
        const val RIM_ALPHA = 0.55f

        /**
         * The bottom bar's effect for a [width] × [height] slice: blur first, then refract the blurred
         * slice (createChainEffect applies the inner effect first). Shared with the notification list,
         * so cards scrolling under the bar get the same treatment as the wallpaper.
         */
        fun barEffect(width: Int, height: Int, blurRadius: Float, top: Float = 0f, bandHeight: Float = height.toFloat()): RenderEffect {
            val refraction = RuntimeShader(EDGE_REFRACTION).apply {
                setFloatUniform("size", width.toFloat(), bandHeight)
                setFloatUniform("top", top)
                setFloatUniform("dispersion", DISPERSION)
                setFloatUniform("flare", FLARE)
            }
            return RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(refraction, "content"),
                TakuProgressiveBlur.effect(width, height, blurRadius, top, bandHeight, dense = true),
            )
        }

        /**
         * Figma "Taku · Edge Refraction" (WGSL on a 90°-rotated node) in AGSL. In the rotated node uv.x
         * runs down the bar and uv.y across it; the WGSL's `tint.z` is the node's output height, which
         * is the bar's on-screen width.
         */
        const val EDGE_REFRACTION = """
            uniform shader content;
            uniform float2 size;
            uniform float top;
            uniform float dispersion;
            uniform float flare;

            float2 toPixels(float2 uv) { return float2((1.0 - uv.y) * size.x, top + uv.x * size.y); }

            half4 main(float2 p) {
                if (p.y < top) return content.eval(p);
                float2 uv = float2((p.y-top) / size.y, 1.0 - p.x / size.x);
                float t = smoothstep(0.0, 1.0, uv.x);
                float stretch = 1.0 + flare * t * t;
                float2 q = float2(uv.x, 0.5 + (uv.y - 0.5) / stretch);
                float shift = dispersion * t * t / max(size.x, 1.0);
                half4 cr = content.eval(toPixels(clamp(q + float2(0.0, shift), float2(0.0), float2(1.0))));
                half4 cg = content.eval(toPixels(q));
                half4 cb = content.eval(toPixels(clamp(q - float2(0.0, shift), float2(0.0), float2(1.0))));
                half a = max(cr.a, max(cg.a, cb.a));
                return half4(cr.r, cg.g, cb.b, a);
            }
        """
    }
}
