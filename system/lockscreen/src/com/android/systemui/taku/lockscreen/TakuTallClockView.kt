package com.android.systemui.taku.lockscreen

import android.content.Context
import android.graphics.BlendMode
import android.graphics.Matrix
import android.graphics.RenderNode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Both clock endpoints and every in-between frame use the same native Canvas view. */
class TakuTallClockView(context: Context, private val compact: Boolean = false) : View(context) {
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
    private val path = Path()
    private val mask = RenderNode("TakuClockGlyphMask")
    private val glass = TakuClockGlass()
    private val fontPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TakuLockscreenFonts.spaceGrotesk
        textSize = 120f
    }
    // Font extraction is cached once, not performed on animation frames.
    private val compactPaths = "0123456789:".associateWith { char ->
        Path().also { fontPaint.getTextPath(char.toString(), 0, 1, 0f, 84f, it) }
    }
    private val transform = Matrix()
    var progress: Float = if (compact) 1f else 0f
        set(value) { field = value; invalidate() }

    var time: String = ""
        set(value) {
            if (field == value) return
            field = value
            contentDescription = value
            requestLayout()
            invalidate()
        }

    fun setColor(color: Int) { glass.color = color; invalidate() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Reserve both endpoints' width so narrow 12-hour times don't clip mid-morph.
        val width = maxOf(TakuClockGlyphs.width(time, 0f), TakuClockGlyphs.width(time, 1f))
        val height = if (compact) TakuClockGlyphs.COMPACT_HEIGHT else TakuClockGlyphs.CELL_HEIGHT
        setMeasuredDimension(resolveSize((width*density).toInt()+paddingLeft+paddingRight, widthMeasureSpec),
            resolveSize((height*density).toInt()+paddingTop+paddingBottom, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (time.isEmpty() || width <= 0) return
        val reservedWidth = maxOf(TakuClockGlyphs.width(time, 0f), TakuClockGlyphs.width(time, 1f))
        // Uniform fit for narrow screens. Never use scaleY to create the elongated numbers.
        val scale = minOf(density, (width-paddingLeft-paddingRight)/reservedWidth)
        if (scale <= 0f) return
        val k = progress.coerceIn(0f, 1f)
        // The authored tall outlines remain unchanged. During the last fifth of the morph,
        // settle optically onto the real font, including its square terminals and original contours.
        // Add weighted coverage in one mask so overlapping outlines do not brighten the face.
        val blend = ((k - 0.8f) / 0.2f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val contentWidth = TakuClockGlyphs.width(time, progress)
        val x = paddingLeft+(width-paddingLeft-paddingRight-contentWidth*scale)/2f
        val y = paddingTop.toFloat() + 1.68f*k*scale
        mask.setPosition(0, 0, width, height)
        val recording = if (canvas.isHardwareAccelerated) mask.beginRecording(width, height) else canvas
        recording.save()
        recording.translate(x, y)
        recording.scale(scale, scale)
        fill.blendMode = if (canvas.isHardwareAccelerated) BlendMode.PLUS else BlendMode.SRC_OVER
        for (character in time) {
            if (blend < 1f) {
                TakuClockGlyphs.path(character, progress, path)
                fill.alpha = ((1f-blend)*255).toInt()
                recording.drawPath(path, fill)
            }
            if (blend > 0f) {
                // Keep baseline aligned with the height morph while settling onto the typeface.
                transform.setScale(1f, (TakuClockGlyphs.CELL_HEIGHT +
                    (TakuClockGlyphs.COMPACT_HEIGHT-TakuClockGlyphs.CELL_HEIGHT)*k) / TakuClockGlyphs.COMPACT_HEIGHT)
                compactPaths[character]?.transform(transform, path)
                fill.alpha = (blend*255).toInt()
                recording.drawPath(path, fill)
            }
            recording.translate(TakuClockGlyphs.advance(character, progress), 0f)
        }
        fill.blendMode = null
        recording.restore()
        if (canvas.isHardwareAccelerated) {
            mask.endRecording()
            glass.apply(mask, density, (0.5888f + (0.64f-0.5888f)*k), height.toFloat())
            canvas.drawRenderNode(mask)
        }
    }
}
