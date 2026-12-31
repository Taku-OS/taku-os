package org.agentos.agent.home.assistant

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** One finger's way across the screen in physical pixels, within one gesture. */
internal data class ScreenStroke(val x: Int, val y: Int, val toX: Int, val toY: Int, val startMs: Long, val durationMs: Long)

/** A mark to draw, in physical pixels. With a [label] only the first point counts: that is where it stands. */
internal class LiveInkMark(val points: List<Pair<Float, Float>>, val size: Float, val color: String, val label: String? = null)

/**
 * What a model's step means on this display. [parse] is the only reader of a step's arguments: whatever is missing,
 * outside the picture or unknown is an [IllegalArgumentException] with words for the model. Pure.
 */
internal sealed interface LiveScreenMove {
  /** Aimed at places of the picture the model was sent. */
  sealed interface Aimed : LiveScreenMove { val at: List<Pair<Int, Int>> }

  data class Touch(val strokes: List<ScreenStroke>) : Aimed {
    override val at get() = strokes.map { it.x to it.y }.distinct()
    /** The one place it touches without moving on it, which can give a field the input. */
    val tapped get() = at.singleOrNull()?.takeIf { strokes.all { it.x == it.toX && it.y == it.toY } }
  }
  class Draw(val mark: LiveInkMark, val erase: Boolean) : Aimed {
    override val at get() = mark.points.map { (x, y) -> x.roundToInt() to y.roundToInt() }
  }
  data object ClearMarks : LiveScreenMove

  /** For whatever field has the focus. */
  sealed interface Keyboard : LiveScreenMove
  data class Type(val text: String) : Keyboard
  data class Edit(val name: String) : Keyboard
  data class Key(val name: String, val ctrl: Boolean, val shift: Boolean) : Keyboard

  data object Back : LiveScreenMove
  data object Home : LiveScreenMove
  data class OpenApp(val name: String) : LiveScreenMove

  companion object {
    private const val TAP_MS = 50L
    private const val TAP_GAP_MS = 80L
    private const val LONG_PRESS_MS = 1_000L
    private const val PINCH_MS = 350L
    private const val MAX_TEXT = 20_000
    private const val MAX_APP_NAME = 80
    private const val MAX_POINTS = 2_000
    private const val MAX_LABEL = 200
    /** Two fingers closer than this, as a part of the shorter side, are one to many apps. */
    private const val PINCH_NEAR = 0.08
    private const val DIAGONAL = 0.7071
    private val ZOOMS = mapOf("small" to 1.6, "medium" to 2.5, "large" to 4.0)
    private val EDITS = setOf("select_all", "copy", "cut", "paste", "undo", "redo")
    private val KEYS = setOf("enter", "backspace", "forward_delete", "tab", "up", "down", "left", "right", "home", "end")

    private val TYPES = setOf("text", "edit", "key")

    /** Whether [action] goes to whatever field has the input, rather than to a place or the phone. */
    fun types(action: String) = action in TYPES

    fun parse(action: String, args: JSONObject, width: Int, height: Int): LiveScreenMove {
      require(width > 0 && height > 0) { "the screen is off" }
      return when (action) {
        "tap" -> {
          val (x, y) = args.point("x", "y", width, height)
          val count = args.optInt("count", 1)
          require(count in 1..3) { "a tap is done once, twice or three times" }
          Touch(List(count) { ScreenStroke(x, y, x, y, it * (TAP_MS + TAP_GAP_MS), TAP_MS) })
        }
        "long_press" -> args.point("x", "y", width, height).let { (x, y) -> Touch(listOf(ScreenStroke(x, y, x, y, 0, LONG_PRESS_MS))) }
        "swipe" -> {
          val (x, y) = args.point("x", "y", width, height)
          val (toX, toY) = args.point("toX", "toY", width, height)
          Touch(listOf(ScreenStroke(x, y, toX, toY, 0, args.optLong("durationMs", 300).coerceIn(100, 2_000))))
        }
        "zoom" -> zoom(args, width, height)
        "draw" -> draw(args, width, height)
        "clear_marks" -> ClearMarks
        "text" -> Type(args.words("text", MAX_TEXT))
        "edit" -> Edit(args.words("edit", MAX_APP_NAME).also { require(it in EDITS) { UNKNOWN } })
        "key" -> {
          val name = args.words("key", MAX_APP_NAME)
          val ctrl = args.optBoolean("ctrl")
          require(name in KEYS || ctrl && name.length == 1 && (name[0] in 'a'..'z' || name[0] in '0'..'9')) { UNKNOWN }
          Key(name, ctrl, args.optBoolean("shift"))
        }
        "back" -> Back
        "home" -> Home
        "open_app" -> OpenApp(args.words("app", MAX_APP_NAME))
        else -> throw IllegalArgumentException(UNKNOWN)
      }
    }

    private const val UNKNOWN = "this phone does not offer that input"

    /** Two fingers on one diagonal, the same way from the middle, kept on the screen. */
    private fun zoom(args: JSONObject, width: Int, height: Int): Touch {
      val (x, y) = args.point("x", "y", width, height)
      val ratio = ZOOMS[args.optString("size", "medium")] ?: throw IllegalArgumentException(UNKNOWN)
      val room = minOf(x, y, width - 1 - x, height - 1 - y) / DIAGONAL
      val far = minOf(minOf(width, height) * PINCH_NEAR * ratio, room)
      val near = far / ratio
      require(near >= minOf(width, height) * PINCH_NEAR / 2) { "too close to the edge to zoom there" }
      fun finger(from: Double, to: Double) = ScreenStroke((x + from * DIAGONAL).roundToInt(), (y + from * DIAGONAL).roundToInt(),
        (x + to * DIAGONAL).roundToInt(), (y + to * DIAGONAL).roundToInt(), 0, PINCH_MS)
      val (start, end) = if (args.optBoolean("in")) near to far else far to near
      return Touch(listOf(finger(-start, -end), finger(start, end)))
    }

    private fun draw(args: JSONObject, width: Int, height: Int): Draw {
      val scaleX = width.toDouble() / args.side("width")
      val scaleY = height.toDouble() / args.side("height")
      val list = args.opt("points") as? JSONArray ?: throw IllegalArgumentException("ink without points")
      require(list.length() in 1..MAX_POINTS) { "ink without usable points" }
      val points = List(list.length()) { index ->
        val pair = list.opt(index) as? JSONArray ?: throw IllegalArgumentException("ink without usable points")
        (pair.optDouble(0) * scaleX).toFloat() to (pair.optDouble(1) * scaleY).toFloat()
      }
      require(points.all { (x, y) -> x.isFinite() && y.isFinite() }) { "ink without usable points" }
      val size = (args.optDouble("size", 5.0) * minOf(scaleX, scaleY)).toFloat()
      require(size.isFinite() && size > 0) { "ink without a size" }
      return Draw(LiveInkMark(points, size.coerceAtMost(minOf(width, height) / 4f), args.optString("color", "primary"),
        (args.opt("label") as? String)?.trim()?.take(MAX_LABEL)?.takeIf(String::isNotEmpty)), args.optBoolean("erase"))
    }

    private fun JSONObject.words(key: String, limit: Int): String =
      (opt(key) as? String)?.takeIf { it.isNotEmpty() && it.length <= limit } ?: throw IllegalArgumentException("$key is missing or too long")

    private fun JSONObject.side(key: String): Int = optInt(key).also { require(it > 0) { "a step without the size of its picture" } }

    /** The middle of the picture's pixel, on this display. */
    private fun JSONObject.point(x: String, y: String, width: Int, height: Int): Pair<Int, Int> {
      fun axis(key: String, picture: Int, display: Int): Int {
        val at = (opt(key) as? Number)?.toInt()
        require(at != null && at in 0 until picture) { "a point outside the picture" }
        return ((at + 0.5) * display / picture).toInt().coerceIn(0, display - 1)
      }
      return axis(x, side("width"), width) to axis(y, side("height"), height)
    }
  }
}

/** The marks of one Live call, oldest first. An eraser takes whole marks away, as nobody draws again what is left of one. */
internal class LiveInkBoard {
  private val drawn = ArrayList<LiveInkMark>()
  val marks: List<LiveInkMark> get() = drawn.toList()

  fun apply(move: LiveScreenMove.Draw) {
    if (!move.erase) {
      drawn.add(move.mark)
      if (drawn.size > MAX_MARKS) drawn.removeAt(0)
      return
    }
    val reach = move.mark.size / 2
    drawn.removeAll { mark -> mark.points.any { (x, y) -> move.mark.points.any { (ex, ey) -> near(x - ex, y - ey, reach + mark.size / 2) } } }
  }

  fun clear() = drawn.clear()

  private fun near(dx: Float, dy: Float, reach: Float) = dx * dx + dy * dy <= reach * reach

  private companion object { const val MAX_MARKS = 64 }
}
