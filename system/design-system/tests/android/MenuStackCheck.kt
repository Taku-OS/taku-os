// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

/**
 * Runs the one-menu-per-window rule on the JVM, compiled with the library for its internal API. Each
 * fake menu does what TakuPopupMenu.show does to its window: on showing, it records the content's
 * accessibility importance, hides the content and registers a Back callback; on closing, it restores
 * what it recorded and unregisters its callback.
 */
object MenuStackCheck {
    private const val VISIBLE = 0
    private const val HIDDEN = 4

    private class Window {
        var importance = VISIBLE
        val backCallbacks = mutableListOf<String>()
    }

    private fun expect(actual: Any?, expected: Any?, message: String) {
        if (actual != expected) throw AssertionError("$message: expected $expected, got $actual")
    }

    private fun show(open: OpenMenus<Window>, window: Window, name: String): TakuShownMenu = open.open(window) {
        val recorded = window.importance
        window.importance = HIDDEN
        window.backCallbacks += name
        TakuShownMenu { closing ->
            window.importance = recorded
            window.backCallbacks -= name
            open.closed(window, closing)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val open = OpenMenus<Window>()
        val window = Window()
        val a = show(open, window, "A")
        expect(window.importance, HIDDEN, "A hides the content")
        val b = show(open, window, "B")
        expect(a.isShowing, false, "Showing B closes A")
        expect(window.backCallbacks, listOf("B"), "Only B's Back callback stays registered")
        expect(window.importance, HIDDEN, "B hides the content")
        a.dismiss()
        expect(window.importance, HIDDEN, "Dismissing the closed A leaves the content hidden under B")
        expect(b.isShowing, true, "B is still open")
        b.dismiss()
        expect(window.importance, VISIBLE, "Closing B restores the content as it was before A")
        expect(window.backCallbacks, emptyList<String>(), "No Back callback remains")
        val c = show(open, window, "C")
        expect(window.importance, HIDDEN, "A menu after them hides the content again")
        c.dismiss()
        expect(window.importance, VISIBLE, "and restores it")
        val other = Window()
        val d = show(open, window, "D")
        val e = show(open, other, "E")
        expect(d.isShowing && e.isShowing, true, "Menus in different windows stay open together")
        d.dismiss(); e.dismiss()
        println("Design-system Android one menu per window: 11 checks passed")
    }
}
