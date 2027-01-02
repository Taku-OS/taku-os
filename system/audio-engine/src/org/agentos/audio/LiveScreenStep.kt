// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject

/**
 * One step a model takes on the phone's screen, in the words every driver shares with whoever carries it
 * out ([LiveAudioEvent.ScreenAction]). Points count from the top left in a grid of [LiveScreenGrid].
 */
internal class LiveScreenStep(val action: String, val args: JSONObject) {
    /** A mark on top of the screen; everything else operates the phone. */
    val draws get() = action == DRAW || action == CLEAR_MARKS

    companion object {
        const val DRAW = "draw"
        const val CLEAR_MARKS = "clear_marks"
        const val MAX_TEXT = 20_000
        const val MAX_APP_NAME = 80
        val KEYS = setOf("enter", "backspace", "forward_delete", "tab", "up", "down", "left", "right", "home", "end")
        val EDITS = setOf("select_all", "copy", "cut", "paste", "undo", "redo")
        val ZOOM_SIZES = setOf("small", "medium", "large")

        fun back() = LiveScreenStep("back", JSONObject())
        fun home() = LiveScreenStep("home", JSONObject())
        fun openApp(name: String) = LiveScreenStep("open_app", JSONObject().put("app", name))
        fun text(value: String) = LiveScreenStep("text", JSONObject().put("text", value))
        fun edit(name: String) = LiveScreenStep("edit", JSONObject().put("edit", name))
        /** [key] is one of [KEYS], or a single letter or digit pressed with Ctrl. */
        fun key(key: String, ctrl: Boolean = false, shift: Boolean = false) =
            LiveScreenStep("key", JSONObject().put("key", key).put("ctrl", ctrl).put("shift", shift))
        fun clearMarks() = LiveScreenStep(CLEAR_MARKS, JSONObject())
    }
}

/** The grid a model points in: the pixels of the picture it was sent, or a fixed scale. */
internal class LiveScreenGrid(val width: Int, val height: Int) {
    private fun args() = JSONObject().put("width", width).put("height", height)

    fun tap(x: Int, y: Int, count: Int = 1) = LiveScreenStep("tap", args().put("x", x).put("y", y).put("count", count))
    fun longPress(x: Int, y: Int) = LiveScreenStep("long_press", args().put("x", x).put("y", y))
    fun swipe(x: Int, y: Int, toX: Int, toY: Int, durationMs: Int) =
        LiveScreenStep("swipe", args().put("x", x).put("y", y).put("toX", toX).put("toY", toY).put("durationMs", durationMs))
    fun zoom(x: Int, y: Int, zoomIn: Boolean, size: String) =
        LiveScreenStep("zoom", args().put("x", x).put("y", y).put("in", zoomIn).put("size", size))

    fun draw(points: List<Pair<Double, Double>>, size: Double, color: String, label: String?, erase: Boolean) =
        LiveScreenStep(LiveScreenStep.DRAW, args().put("points", JSONArray().apply { points.forEach { (x, y) -> put(JSONArray().put(x).put(y)) } })
            .put("size", size).put("color", color).put("label", label ?: JSONObject.NULL).put("erase", erase))
}
