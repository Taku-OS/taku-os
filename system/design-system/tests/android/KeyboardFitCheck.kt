// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

/**
 * Runs the sheet's keyboard rule on the JVM, compiled with the library for its internal API. The fake
 * window does what Android 16 does to a floating one: a keyboard change only sends it insets, measured
 * against where the window is; it moves above the keyboard when it is laid out.
 */
object KeyboardFitCheck {
    private const val SCREEN = 2274
    private const val MARGIN = 42

    private class SheetWindow(private val movable: Boolean = true) {
        private val fit = KeyboardFit()
        private var keyboard = 0
        var bottom = SCREEN - MARGIN
        var layouts = 0

        fun keyboard(height: Int) {
            keyboard = height
            sendInsets()
        }

        fun sendInsets() {
            if (!fit.needsLayout(keyboard > 0, maxOf(0, bottom - (SCREEN - keyboard)))) return
            check(++layouts < 10) { "The sheet keeps asking for layouts" }
            val fitted = SCREEN - keyboard - MARGIN
            if (!movable || fitted == bottom) return
            bottom = fitted
            sendInsets()
        }
    }

    private fun expect(actual: Any?, expected: Any?, message: String) {
        if (actual != expected) throw AssertionError("$message: expected $expected, got $actual")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val sheet = SheetWindow()
        sheet.sendInsets()
        expect(sheet.layouts, 0, "Without a keyboard nothing is laid out again")
        sheet.keyboard(670)
        expect(sheet.bottom, SCREEN - 670 - MARGIN, "The keyboard lifts the sheet above it")
        expect(sheet.layouts, 1, "with one layout")
        sheet.sendInsets()
        expect(sheet.layouts, 1, "Insets that change nothing need no layout")
        sheet.keyboard(776)
        expect(sheet.bottom, SCREEN - 776 - MARGIN, "A keyboard that grows over the sheet lifts it further")
        sheet.keyboard(0)
        expect(sheet.bottom, SCREEN - MARGIN, "Closing the keyboard brings the sheet back down")
        sheet.keyboard(670)
        expect(sheet.bottom, SCREEN - 670 - MARGIN, "Reopening it, as after a refused link, lifts the sheet again")
        val stuck = SheetWindow(movable = false)
        stuck.keyboard(670)
        repeat(3) { stuck.sendInsets() }
        expect(stuck.layouts, 1, "A window that cannot move is not laid out over and over")
        println("Design-system Android sheet above the keyboard: 8 checks passed")
    }
}
