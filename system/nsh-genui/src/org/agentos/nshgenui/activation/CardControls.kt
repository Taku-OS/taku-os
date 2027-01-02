package org.agentos.nshgenui.activation

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import org.agentos.genui.CardControl
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Mirror the named controls of one embedded window. Keep actions on the real views. */
internal class CardControls(private val root: ViewGroup) {
    // A recycled host may still receive a click for the previous card.
    private companion object {
        val nextId = AtomicInteger()
        const val MAX_NODES = 64
        const val MAX_LABEL = 256
    }
    private val ids = WeakHashMap<View, Int>()
    private var targets = emptyMap<Int, View>()
    private var published = emptyList<CardControl>()

    fun refresh(publish: (List<CardControl>) -> Unit) {
        val controls = mutableListOf<CardControl>()
        val views = mutableMapOf<Int, View>()
        fun visit(view: View) {
            if (controls.size >= MAX_NODES || view.visibility != View.VISIBLE || view.alpha == 0f ||
                view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) return
            val bounds = Rect()
            if (!view.getLocalVisibleRect(bounds)) return
            root.offsetDescendantRectToMyCoords(view, bounds)
            val info = view.createAccessibilityNodeInfo()
            if (info.isPassword || info.isAccessibilityDataSensitive) return
            val first = controls.size
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
            if (view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO) return
            val click = info.isClickable || info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            val children = controls.subList(first, controls.size)
            var label = (info.contentDescription ?: info.text)?.toString().orEmpty()
            // Segmented controls expose the label on a child and the click on its parent.
            if (click && children.isNotEmpty() && children.none { it.clickable }) {
                if (label.isBlank()) label = children.joinToString(" ") { it.label }
                children.clear()
            }
            if (label.isBlank() || controls.size >= MAX_NODES) return
            val id = ids.getOrPut(view) { nextId.incrementAndGet() }
            controls.add(CardControl(id, label.take(MAX_LABEL), info.className.toString(), bounds,
                click, info.isEnabled, info.isSelected, info.isCheckable, info.isChecked))
            if (click && info.isEnabled) views[id] = view
        }
        visit(root)
        targets = views
        if (controls == published) return
        published = controls
        publish(controls)
    }

    fun click(id: Int) {
        val view = targets[id] ?: return
        if (view.isShown && view.isEnabled && view.getLocalVisibleRect(Rect())) {
            view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
        }
    }
}
