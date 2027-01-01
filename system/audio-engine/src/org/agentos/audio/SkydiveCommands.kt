// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** A command that cannot be carried out here; the call goes on. [message] may be told to the model. */
internal class SkydiveRejected(message: String) : IllegalArgumentException(message)

internal sealed interface SkydiveCommand {
    /** Operates the phone or draws on it. */
    data class Step(val step: LiveScreenStep) : SkydiveCommand
    data class Say(val text: String) : SkydiveCommand
    /** Work for Taku Agent. */
    data class Task(val prompt: String) : SkydiveCommand
    data class Wait(val millis: Long) : SkydiveCommand
    /** Wants to see the area around a point of the picture enlarged. */
    data class Look(val x: Int, val y: Int) : SkydiveCommand
    /** Changes nothing on the phone: a pointer moved, a modifier held, a request finished. */
    data object Nothing : SkydiveCommand
    data object Hangup : SkydiveCommand
}

/**
 * Reads the desktop commands Skydive sends, in pixels of the picture it was sent, as steps on a phone.
 * An [IllegalArgumentException] refuses that one command.
 */
internal class SkydiveCommands(val width: Int, val height: Int) {
    private data class Point(val x: Int, val y: Int)
    private val grid = LiveScreenGrid(width, height)
    private var cursor = Point(width / 2, height / 2)
    private var dragStart: Point? = null
    private val held = linkedSetOf<String>()
    private val pens = HashMap<String, Pair<Double, Double>>()
    private var lastPen: Pair<Double, Double>? = null

    val heldModifiers: List<String> get() = held.toList()

    /** Aimed at coordinates, so only good for a picture taken after the screen last changed. */
    fun aimed(command: JSONObject): Boolean = when(command.optString("type")) {
        "computer.click", "computer.scroll", "computer.drag" -> true
        // Letting go of a key touches nothing.
        "computer.release" -> dragStart != null
        else -> local(command)?.startsWith("zoom") == true
    }

    /** Needs neither the picture nor the commands before it: a reply, or the end of the call. */
    fun independent(command: JSONObject): Boolean = command.optString("type") == "computer.hangup" ||
        local(command).let { it != null && verb(it) in setOf("say", "task") }

    /** Names an app and nothing on the screen. */
    fun opensApp(command: JSONObject): Boolean = local(command)?.let(::verb) == "open"

    fun discardDrag() { dragStart = null }

    fun parse(command: JSONObject): SkydiveCommand {
        val type = command.optString("type")
        if(type in DRAWINGS) return SkydiveCommand.Step(if(type.endsWith(".clear")) clearMarks() else draw(command))
        val modifiers = held + modifiers(command.opt("modifiers"))
        if(modifiers.isNotEmpty() && type !in CHORDS && type !in UNAFFECTED) throw SkydiveRejected("a modifier key is held")
        return when(type) {
            "computer.move" -> {
                require(command.has("x") || command.has("y"))
                cursor = point(command, cursor)
                SkydiveCommand.Nothing
            }
            "computer.click" -> click(command)
            "computer.drag" -> dragCommand(command)
            "computer.hold" -> {
                val key = (text(command, "key") ?: text(command, "button") ?: invalid()).lowercase()
                if(key == "left") dragStart = cursor
                else held += key.takeIf { it in MODIFIERS } ?: throw SkydiveRejected("only modifier keys can be held")
                SkydiveCommand.Nothing
            }
            "computer.release" -> {
                val key = (text(command, "key") ?: text(command, "button"))?.lowercase()
                if(key == null) held.clear() else held -= key
                val start = dragStart?.takeIf { key == null || key == "left" } ?: return SkydiveCommand.Nothing
                dragStart = null
                if(start == cursor) SkydiveCommand.Nothing else drag(start, cursor)
            }
            "computer.scroll" -> {
                val dx = number(command.opt("dx") ?: command.opt("delta_x") ?: 0)
                val dy = number(command.opt("dy") ?: command.opt("delta_y") ?: command.opt("y") ?: 0)
                require(dx != 0.0 || dy != 0.0)
                val (fromX, toX) = scroll(cursor.x, dx, width)
                val (fromY, toY) = scroll(cursor.y, dy, height)
                SkydiveCommand.Step(grid.swipe(fromX, fromY, toX, toY, SCROLL_MS))
            }
            "computer.text" -> {
                val value = text(command, "text") ?: invalid()
                local(command)?.let { return local(it) }
                // Text stays text while a modifier was left down; one character with Cmd or Ctrl is a shortcut.
                step(if(value.length == 1 && modifiers.any { it != "shift" }) key(value, modifiers) else typed(value))
            }
            "computer.press" -> {
                val character = text(command, "character")
                step(if(character != null && modifiers.isEmpty()) typed(character) else key(character ?: text(command, "key") ?: invalid(), modifiers))
            }
            "computer.hotkey" -> {
                val keys = command.optJSONArray("keys")?.let { list -> List(list.length()) { list.opt(it)?.toString() ?: invalid() } }
                    ?: (text(command, "name") ?: invalid()).let { if('+' in it && it.length > 1) it.split('+') else listOf(it) }
                require(keys.isNotEmpty() && keys.none(String::isBlank))
                step(key(keys.last().trim(), modifiers + modifiers(JSONArray(keys.dropLast(1)))))
            }
            "computer.sleep", "computer.wait" -> {
                val millis = if(command.has("ms")) number(command.opt("ms"))
                    else (command.opt("duration") ?: command.opt("seconds"))?.let { number(it) * 1000 } ?: 250.0
                require(millis >= 0.0)
                SkydiveCommand.Wait(millis.toLong().coerceAtMost(LONGEST_WAIT_MS))
            }
            "computer.inspect" -> {
                if(command.has("x") || command.has("y")) cursor = exact(command, cursor)
                SkydiveCommand.Nothing
            }
            "computer.stop" -> { held.clear(); dragStart = null; SkydiveCommand.Nothing }
            "computer.confirm.cancel" -> SkydiveCommand.Nothing
            "computer.confirm" -> throw SkydiveRejected("this phone has no confirmation dialog; ask the user aloud")
            "computer.hangup" -> SkydiveCommand.Hangup
            else -> invalid()
        }
    }

    private fun click(command: JSONObject): SkydiveCommand {
        if(command.has("x") || command.has("y")) cursor = exact(command, cursor)
        val count = (command.opt("count") ?: command.opt("clicks"))?.let { number(it).also { n -> require(n == n.toInt().toDouble()) }.toInt() } ?: 1
        return step(when(if(command.has("button")) text(command, "button") else "left") {
            "left" -> { require(count in 1..3); grid.tap(cursor.x, cursor.y, count) }
            "right" -> { require(count == 1); grid.longPress(cursor.x, cursor.y) }
            else -> invalid()
        })
    }

    private fun dragCommand(command: JSONObject): SkydiveCommand {
        require(!command.has("button") || text(command, "button") == "left")
        val start = if(command.has("from")) exact(command.optJSONObject("from") ?: invalid(), cursor) else cursor
        if(!command.has("to") && !command.has("x") && !command.has("y")) {
            dragStart = start; cursor = start
            return SkydiveCommand.Nothing
        }
        dragStart = null
        return drag(start, exact(if(command.has("to")) command.optJSONObject("to") ?: invalid() else command, start))
    }

    private fun drag(start: Point, end: Point): SkydiveCommand {
        cursor = end
        return step(grid.swipe(start.x, start.y, end.x, end.y, DRAG_MS))
    }

    /** What follows `@taku` in typed text, or null for text meant for the focused field. */
    private fun local(command: JSONObject): String? {
        if(command.optString("type") != "computer.text") return null
        val value = command.optString("text").trim()
        if(!value.startsWith(LOCAL, ignoreCase = true)) return null
        val request = value.drop(LOCAL.length)
        return request.trim().takeIf { request.isEmpty() || request.first().isWhitespace() }
    }

    private fun verb(request: String) = request.takeWhile { !it.isWhitespace() }.lowercase()

    private fun local(request: String): SkydiveCommand {
        val verb = verb(request)
        val rest = request.drop(verb.length).trim()
        fun argument(limit: Int): String {
            if(rest.isEmpty()) throw SkydiveRejected("@taku $verb needs an argument")
            if(rest.length > limit) throw SkydiveRejected("@taku $verb is limited to $limit characters")
            return rest
        }
        return when(verb) {
            "say" -> SkydiveCommand.Say(argument(MAX_SPOKEN))
            "task" -> SkydiveCommand.Task(argument(MossWireProtocol.TOOL_TEXT_CHARS))
            "open" -> step(LiveScreenStep.openApp(argument(LiveScreenStep.MAX_APP_NAME)))
            "look" -> look(rest)
            "zoom", "zoom-in", "zoom-out" -> step(zoom(request.lowercase().replaceFirst("zoom-", "zoom ")))
            else -> throw SkydiveRejected("unknown @taku command")
        }
    }

    private fun look(rest: String): SkydiveCommand {
        val point = rest.trim('(', ')').split(',', ' ').filter(String::isNotBlank)
        if(point.isEmpty()) return SkydiveCommand.Look(cursor.x, cursor.y)
        if(point.size != 2) throw SkydiveRejected("@taku look needs one x,y point")
        return SkydiveCommand.Look(axis(point[0], 0, width), axis(point[1], 0, height))
    }

    private fun zoom(request: String): LiveScreenStep {
        val words = request.split(' ', ',', '(', ')').filter(String::isNotBlank)
        val zoomIn = when(words.getOrNull(1)) { "in" -> true; "out" -> false; else -> throw SkydiveRejected("unknown @taku command") }
        val (sizes, numbers) = words.drop(2).partition { it in LiveScreenStep.ZOOM_SIZES }
        if(sizes.size > 1 || numbers.size !in setOf(0, 2)) throw SkydiveRejected("invalid @taku zoom arguments")
        cursor = if(numbers.isEmpty()) Point(width / 2, height / 2)
            else Point(axis(numbers[0].toDoubleOrNull(), 0, width), axis(numbers[1].toDoubleOrNull(), 0, height))
        dragStart = null
        return grid.zoom(cursor.x, cursor.y, zoomIn, sizes.firstOrNull() ?: "medium")
    }

    private fun step(step: LiveScreenStep) = SkydiveCommand.Step(step)

    private fun typed(value: String): LiveScreenStep {
        if(value.length > LiveScreenStep.MAX_TEXT) throw SkydiveRejected("text is limited to ${LiveScreenStep.MAX_TEXT} characters at a time")
        return LiveScreenStep.text(value)
    }

    /** Skydive drives a Mac, so Cmd, Ctrl and Option all appear; Android text fields know Ctrl and Shift. */
    private fun key(raw: String, modifiers: Set<String>): LiveScreenStep {
        val name = raw.lowercase()
        val editor = EDITOR_KEYS[name]
        if(modifiers.isEmpty()) return when(name) {
            "escape", "esc", "back" -> LiveScreenStep.back()
            "show_desktop", "home", "spotlight", "spotlight_window" -> LiveScreenStep.home()
            "space" -> typed(" ")
            in LiveScreenStep.EDITS -> LiveScreenStep.edit(name)
            else -> if(editor != null) LiveScreenStep.key(editor) else if(raw.length == 1) typed(raw) else invalid()
        }
        val command = modifiers.any { it in COMMAND_KEYS }
        val control = modifiers.any { it in CONTROL_KEYS }
        val option = modifiers.any { it in OPTION_KEYS }
        val shift = "shift" in modifiers
        val letter = name.singleOrNull()?.takeIf { it in 'a'..'z' || it in '0'..'9' }
        val edge = when(editor) { "left", "up" -> "home"; "right", "down" -> "end"; else -> null }
        return when {
            command && !control && !option && letter != null && letter in SHORTCUTS ->
                LiveScreenStep.edit(if(letter == 'z' && shift) "redo" else SHORTCUTS.getValue(letter))
            command && edge != null -> LiveScreenStep.key(edge, ctrl = editor == "up" || editor == "down", shift = shift)
            // Option moves by word on a Mac. Ctrl does the same here.
            option && !command && !control && editor in setOf("left", "right", "backspace") -> LiveScreenStep.key(editor!!, ctrl = true, shift = shift)
            option -> null
            // Cmd+Tab and the like switch windows on a Mac.
            command || control -> (editor?.takeIf { it != "tab" } ?: letter?.toString())?.let { LiveScreenStep.key(it, ctrl = true, shift = shift) }
            editor != null -> LiveScreenStep.key(editor, shift = shift)
            letter != null -> typed(raw.uppercase())
            else -> null
        } ?: throw SkydiveRejected("this key combination does nothing on a phone")
    }

    private fun modifiers(source: Any?): Set<String> {
        if(source == null || source == JSONObject.NULL) return emptySet()
        val list = source as? JSONArray ?: invalid()
        return (0 until list.length()).mapTo(linkedSetOf()) { list.opt(it).toString().trim().lowercase() }
            .onEach { if(it !in MODIFIERS) throw SkydiveRejected("unknown modifier key") }
    }

    private fun scroll(at: Int, delta: Double, size: Int): Pair<Int, Int> {
        if(delta == 0.0) return at to at
        val distance = abs(delta).coerceIn(size * 0.1, size * 0.65).roundToInt()
        val low = (at - distance / 2).coerceIn(size / 10, size - size / 10 - distance)
        // A negative wheel delta moves down the page, so the finger swipes up.
        return if(delta < 0) low + distance to low else low to low + distance
    }

    private fun exact(source: JSONObject, base: Point): Point {
        require(source.has("x") && source.has("y"))
        return point(source, base)
    }

    private fun point(source: JSONObject, base: Point) = Point(axis(source.opt("x"), base.x, width), axis(source.opt("y"), base.y, height))

    private fun axis(value: Any?, previous: Int, size: Int): Int {
        val at = when(value) {
            null -> return previous
            is JSONObject -> {
                require(value.has("absolute") != value.has("relative"))
                if(value.has("absolute")) number(value.opt("absolute")) else (previous + number(value.opt("relative"))).coerceIn(0.0, size - 1.0)
            }
            else -> number(value)
        }
        if(at < 0 || at >= size) throw SkydiveRejected("a point outside the picture")
        return at.roundToInt().coerceAtMost(size - 1)
    }

    fun clearMarks(): LiveScreenStep { pens.clear(); lastPen = null; return LiveScreenStep.clearMarks() }

    fun label(text: String): LiveScreenStep = grid.draw(listOf(unplaced), LABEL_SIZE, "primary", text, erase = false)

    private val unplaced get() = width * 0.06 to height * 0.65

    private fun draw(command: JSONObject): LiveScreenStep {
        val words = displayText(command)
        val type = command.optString("type").substringAfterLast('.')
        val tool = type.takeIf { it in LABELS } ?: text(command, "tool")?.lowercase() ?: if(words == null) "pen" else "text1"
        val label = if(tool in LABELS || tool !in STROKES && words != null) words ?: throw SkydiveRejected("a label without text") else null
        val points = try { inkPoints(command, pens[tool] ?: lastPen) } catch(error: SkydiveRejected) { if(label == null) throw error; listOf(unplaced) }
        pens[tool] = points.last(); lastPen = points.last()
        val size = (command.opt("size") as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0 }?.coerceAtMost(2.0 * maxOf(width, height))
            ?: if(label != null) LABEL_SIZE else PEN_SIZE
        return grid.draw(points, size, text(command, "color") ?: "primary", label, erase = tool == "eraser")
    }

    private fun inkPoints(command: JSONObject, start: Pair<Double, Double>?): List<Pair<Double, Double>> {
        val source = POINT_KEYS.firstNotNullOfOrNull(command::opt) ?: command.takeIf { it.has("x") && it.has("y") } ?: throw SkydiveRejected("ink without points")
        val list = source as? JSONArray
        val flat = list != null && list.length() >= 2 && list.length() % 2 == 0 && (0 until list.length()).all { list.opt(it) is Number }
        val pairs = when {
            flat -> (0 until list!!.length() step 2).map { list.opt(it) to list.opt(it + 1) }
            list != null -> List(list.length()) { inkPair(list.opt(it)) }
            else -> listOf(inkPair(source))
        }
        if(pairs.isEmpty() || pairs.size > MAX_INK_POINTS) throw SkydiveRejected("ink without usable points")
        var previous = start
        return pairs.map { (x, y) -> (inkAxis(x, previous?.first) to inkAxis(y, previous?.second)).also { previous = it } }
    }

    private fun inkPair(point: Any?): Pair<Any?, Any?> = when(point) {
        is JSONArray -> if(point.length() == 2) point.opt(0) to point.opt(1) else null
        is JSONObject -> if(point.has("x") && point.has("y")) point.opt("x") to point.opt("y") else null
        is String -> point.split(',').map(String::trim).takeIf { it.size == 2 }?.let { it[0] to it[1] }
        else -> null
    } ?: throw SkydiveRejected("a point that is not an x,y pair")

    private fun inkAxis(value: Any?, previous: Double?): Double {
        val relative = value is JSONObject && value.has("relative") || value is String && value.firstOrNull() in setOf('+', '-')
        val amount = number(if(value is JSONObject) value.opt("relative") ?: value.opt("absolute") else value)
        if(abs(amount) > MAX_INK_COORDINATE) throw SkydiveRejected("a coordinate outside the picture")
        return if(relative) amount + (previous ?: throw SkydiveRejected("a relative point with nothing drawn before it")) else amount
    }

    private fun number(value: Any?): Double = (if(value is String) value.toDoubleOrNull() else (value as? Number)?.toDouble())
        ?.takeIf(Double::isFinite) ?: throw SkydiveRejected("a coordinate that is not a number")

    private fun text(source: JSONObject, key: String): String? = (source.opt(key) as? String)?.takeIf(String::isNotEmpty)

    private fun invalid(): Nothing = throw SkydiveRejected("an unsupported or incomplete command")

    companion object {
        /** Typed text that starts with this is a request to the phone itself. */
        const val LOCAL = "@taku"
        const val MAX_SPOKEN = 1_000
        private const val SCROLL_MS = 300
        private const val DRAG_MS = 350
        private const val LONGEST_WAIT_MS = 10_000L
        private const val LABEL_SIZE = 26.0
        private const val PEN_SIZE = 5.0
        private const val MAX_INK_POINTS = 2_000
        private const val MAX_INK_COORDINATE = 1_000_000.0
        private val POINT_KEYS = listOf("points", "at", "origin", "point", "position", "anchor")
        private val STROKES = setOf("pen", "pen2", "pen3", "pen4", "pen5", "pen6", "pen7", "eraser")
        private val LABELS = setOf("text1", "text", "label")
        /** `computer.text` is the keyboard; only these names may draw a label. */
        private val DRAWINGS = setOf("computer.ink", "computer.text1", "computer.label", "computer.annotations.clear", "annotations.clear") +
            listOf("annotation", "annotations", "drawing").flatMap { prefix -> listOf("text", "text1", "label", "ink", "clear").map { "$prefix.$it" } }
        private val CHORDS = setOf("computer.text", "computer.press", "computer.hotkey", "computer.hold", "computer.release")
        /** A held key changes nothing about these. */
        private val UNAFFECTED = setOf("computer.move", "computer.wait", "computer.sleep", "computer.inspect", "computer.stop", "computer.hangup",
            "computer.confirm", "computer.confirm.cancel")
        private val COMMAND_KEYS = setOf("cmd", "command", "super", "meta", "win")
        private val CONTROL_KEYS = setOf("ctrl", "control")
        private val OPTION_KEYS = setOf("alt", "option")
        private val MODIFIERS = COMMAND_KEYS + CONTROL_KEYS + OPTION_KEYS + "shift"
        private val SHORTCUTS = mapOf('a' to "select_all", 'c' to "copy", 'x' to "cut", 'v' to "paste", 'z' to "undo", 'y' to "redo")
        private val EDITOR_KEYS = mapOf("return" to "enter", "enter" to "enter", "delete" to "backspace", "backspace" to "backspace",
            "forward_delete" to "forward_delete", "tab" to "tab", "up" to "up", "arrowup" to "up", "down" to "down", "arrowdown" to "down",
            "left" to "left", "arrowleft" to "left", "right" to "right", "arrowright" to "right", "end" to "end")

        fun displayText(source: JSONObject): String? = listOf("text", "label", "title", "label_text")
            .firstNotNullOfOrNull { (source.opt(it) as? String)?.takeIf(String::isNotBlank) }
    }
}
