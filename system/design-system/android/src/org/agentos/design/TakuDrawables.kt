package org.agentos.design

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.text.method.ReplacementTransformationMethod
import android.view.TouchDelegate
import android.view.View
import android.widget.ImageView

/** Tinted design-system glyphs. The drawables ship in the library's res/drawable as white vectors. */
object TakuIcons {
    /** [icon] tinted [color], sized [sizeDp]; null when the resource is not packaged. */
    @JvmStatic
    fun drawable(context: Context, icon: TakuIcon, color: Int, sizeDp: Float): Drawable? {
        @Suppress("DiscouragedApi")
        val id = context.resources.getIdentifier(icon.resource, "drawable", context.packageName)
        if (id == 0) return null
        val drawable = context.getDrawable(id)?.mutate() ?: return null
        drawable.setTint(color)
        val size = TakuTheme.dpInt(context, sizeDp)
        drawable.setBounds(0, 0, size, size)
        return drawable
    }

    /** Shows [icon] in [view] at [sizeDp] in [color]. */
    @JvmStatic
    fun apply(view: ImageView, icon: TakuIcon, color: Int, sizeDp: Float) {
        view.setImageDrawable(drawable(view.context, icon, color, sizeDp))
        view.scaleType = ImageView.ScaleType.CENTER
    }
}

/** Small view helpers the components share. */
object TakuViews {
    /**
     * Extends [view]'s touch area to the 48dp target without changing its size. Call after it is
     * attached; the parent delegates touches in the enlarged rectangle to it.
     */
    @JvmStatic
    fun expandTouchTarget(view: View) {
        val parent = view.parent as? View ?: return
        parent.post {
            val rect = Rect()
            view.getHitRect(rect)
            val target = TakuTheme.dpInt(view.context, TakuSize.TOUCH_TARGET)
            val dx = maxOf(0, (target - rect.width()) / 2)
            val dy = maxOf(0, (target - rect.height()) / 2)
            rect.inset(-dx, -dy)
            parent.touchDelegate = TouchDelegate(rect, view)
        }
    }

    /** Pressed and disabled feedback as whole-control opacity (0.8 and the given disabled value). */
    @JvmStatic
    @JvmOverloads
    fun stateAlpha(view: View, disabledAlpha: Float = TakuOpacity.DISABLED, pressedAlpha: Float = TakuOpacity.PRESSED) {
        view.alpha = when {
            !view.isEnabled -> disabledAlpha
            view.isPressed -> pressedAlpha
            else -> 1f
        }
    }
}

/** Title case for the Hanken titles (Figma textCase TITLE): every word starts with a capital. */
internal object TitleCase : ReplacementTransformationMethod() {
    override fun getOriginal(): CharArray = CharArray(0)
    override fun getReplacement(): CharArray = CharArray(0)

    override fun getTransformation(source: CharSequence, view: View): CharSequence {
        val out = StringBuilder(source.length)
        var start = true
        for (char in source) {
            out.append(if (start && char.isLetter()) char.titlecaseChar() else char)
            start = char.isWhitespace()
        }
        return out
    }
}
