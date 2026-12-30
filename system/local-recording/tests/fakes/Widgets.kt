package android.widget

import android.content.Context
import android.view.WindowInsets

class LinearLayout(c: Context) {
    companion object { const val VERTICAL = 1 }
    fun setOrientation(o: Int) {}
    fun postDelayed(action: Runnable, delay: Long) {}
    fun removeCallbacks(action: Runnable) {}
    fun removeAllViews() { Button.all.clear() }
    fun addView(v: Any) { if (v is Button) Button.all.add(v) }
}
class ScrollView(c: Context) {
    fun interface Listener { fun apply(view: ScrollView, insets: WindowInsets): WindowInsets }
    fun setOnApplyWindowInsetsListener(l: Listener) {}
    fun setPadding(a: Int, b: Int, c: Int, d: Int) {}
    fun addView(v: Any) {}
}
class TextView(c: Context) {
    fun setText(id: Int) {}
    fun setTextSize(size: Int) {}
    fun setPadding(a: Int, b: Int, c: Int, d: Int) {}
}
class Button(c: Context) : android.view.View(c) {
    companion object { @JvmField val all = java.util.concurrent.CopyOnWriteArrayList<Button>() }
    fun interface Listener { fun click(v: Button) }
    private lateinit var listener: Listener
    var text: CharSequence = ""
    fun setOnTouchListener(l: (Button,android.view.MotionEvent) -> Boolean) {}
    var minHeight = 0
    var background: Any? = null
    fun setTextColor(color: Int) {}
    fun setPadding(l: Int, t: Int, r: Int, b: Int) {}
    var isAllCaps = false
    var filterTouchesWhenObscured = false
    fun setOnClickListener(l: Listener) { listener = l }
    var focused = true
    fun hasWindowFocus() = focused
    fun click() = listener.click(this)
}
object Toast {
    const val LENGTH_LONG = 1
    @Volatile @JvmField var shown = false
    @JvmStatic fun makeText(c: Context, id: Int, duration: Int) = this
    fun show() { shown = true }
}
class FrameLayout(c: Context) : android.view.View(c) {
    init { isAttachedToWindow = true; windowToken = android.window.WindowInfosListener.shade }
    var child: Button? = null
    fun addView(v:Button) {
        child = v
        v.parent = this
        v.windowToken = windowToken
        v.isAttachedToWindow = true
    }
    fun removeView(v:Button) {
        child = null
        v.parent = null
        v.isAttachedToWindow = false
    }
}
