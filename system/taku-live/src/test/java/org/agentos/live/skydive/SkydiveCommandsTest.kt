package org.agentos.live.skydive

import org.agentos.live.control.ScreenGesture
import org.agentos.live.control.ScreenPoint
import org.agentos.live.control.ScreenPrimitives
import org.agentos.live.control.TextEdit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class SkydiveCommandsTest {
    private val commands = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920))

    private fun parse(body: String) = commands.parse(Json.parseToJsonElement(body).jsonObject)

    private fun input(body: String) = (parse(body) as ScreenCommand.Input).command

    @Test
    fun `drag and long press scale image pixels to the phone screen`() {
        parse("""{"type":"computer.move","x":{"absolute":160},"y":{"absolute":576}}""")
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(270, 960), ScreenPoint(270, 960), ScreenPrimitives.LONG_PRESS_MS),
            input("""{"type":"computer.click","button":"right"}"""),
        )
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(270, 960), ScreenPoint(810, 480), 350),
            input("""{"type":"computer.drag","to":{"x":{"relative":320},"y":{"absolute":288}}}"""),
        )
        assertEquals(ScreenPrimitives.tap(ScreenPoint(810, 480)), input("""{"type":"computer.click"}"""))
    }

    @Test
    fun `a drag sent as mouse down and move becomes one Android swipe on release`() {
        parse("""{"type":"computer.move","x":320,"y":990}""")
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.drag"}"""))
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.move","y":210}"""))
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1650), ScreenPoint(540, 350), 350),
            input("""{"type":"computer.release","button":"left"}"""),
        )
        parse("""{"type":"computer.move","y":990}""")
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.hold","button":"left"}"""))
        parse("""{"type":"computer.move","y":210}""")
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1650), ScreenPoint(540, 350), 350),
            input("""{"type":"computer.release","button":"left"}"""),
        )
        parse("""{"type":"computer.drag"}""")
        commands.discardDrag()
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.release"}"""))
    }

    @Test
    fun `a negative wheel delta moves down the page with an upward swipe`() {
        parse("""{"type":"computer.move","x":320,"y":1100}""")
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1728), ScreenPoint(540, 1248), 300),
            input("""{"type":"computer.scroll","dy":-288,"dx":0}"""),
        )
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1248), ScreenPoint(540, 1728), 300),
            input("""{"type":"computer.scroll","dy":288,"dx":0}"""),
        )
        assertEquals(ScreenPrimitives.global(ScreenPrimitives.GLOBAL_BACK), input("""{"type":"computer.press","key":"escape"}"""))
        assertEquals(ScreenPrimitives.global(ScreenPrimitives.GLOBAL_HOME), input("""{"type":"computer.hotkey","name":"show_desktop"}"""))
        assertEquals(ScreenPrimitives.inputCommand(" + %", false), input("""{"type":"computer.text","text":" + %"}"""))
    }

    private fun refused(body: String) = (runCatching { parse(body) }.exceptionOrNull() as? SkydiveRejected)?.reason

    @Test
    fun `a held modifier never turns a chord into a bare key`() {
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.hold","key":"cmd"}"""))
        assertEquals(listOf("cmd"), commands.heldModifiers)
        assertEquals(ScreenPrimitives.edit(TextEdit.SELECT_ALL), input("""{"type":"computer.press","key":"a"}"""))
        assertEquals(ScreenPrimitives.edit(TextEdit.SELECT_ALL), input("""{"type":"computer.text","text":"a"}"""))
        // A forgotten modifier must not block typing.
        assertEquals(ScreenPrimitives.inputCommand("hello", false), input("""{"type":"computer.text","text":"hello"}"""))
        for (chord in listOf(
            """{"type":"computer.click","x":100,"y":100}""",
            """{"type":"computer.scroll","dy":-100}""",
        )) {
            assertEquals(chord, "a modifier key is held", refused(chord))
        }
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.release","key":"cmd"}"""))
        assertEquals(ScreenPrimitives.inputCommand("a", false), input("""{"type":"computer.press","key":"a"}"""))
        parse("""{"type":"computer.hold","key":"shift"}""")
        assertEquals(ScreenPrimitives.inputCommand("a", false), input("""{"type":"computer.text","text":"a"}"""))
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.release"}"""))
        assertEquals(emptyList<String>(), commands.heldModifiers)
        assertEquals("only modifier keys can be held", refused("""{"type":"computer.hold","key":"w"}"""))
    }

    @Test
    fun `Mac shortcuts become the editing commands of an Android text field`() {
        for ((keys, action) in listOf(
            listOf("cmd", "a") to TextEdit.SELECT_ALL,
            listOf("cmd", "c") to TextEdit.COPY,
            listOf("command", "X") to TextEdit.CUT,
            listOf("cmd", "v") to TextEdit.PASTE,
            listOf("cmd", "z") to TextEdit.UNDO,
            listOf("cmd", "shift", "z") to TextEdit.REDO,
            listOf("cmd", "y") to TextEdit.REDO,
        )) {
            val json = keys.joinToString { "\"$it\"" }
            assertEquals(json, ScreenPrimitives.edit(action), input("""{"type":"computer.hotkey","keys":[$json]}"""))
            val modifiers = keys.dropLast(1).joinToString { "\"$it\"" }
            assertEquals(json, ScreenPrimitives.edit(action), input("""{"type":"computer.press","key":"${keys.last()}","modifiers":[$modifiers]}"""))
        }
        assertEquals(ScreenPrimitives.edit(TextEdit.PASTE), input("""{"type":"computer.hotkey","name":"cmd+v"}"""))
        assertEquals(ScreenPrimitives.edit(TextEdit.COPY), input("""{"type":"computer.hotkey","name":"copy"}"""))
    }

    @Test
    fun `editor keys keep their meaning and Mac cursor moves are translated`() {
        val ctrl = ScreenPrimitives.META_CTRL
        val shift = ScreenPrimitives.META_SHIFT
        for ((body, expected) in listOf(
            """"key":"return"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_ENTER),
            """"key":"delete"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_BACKSPACE),
            """"key":"Tab"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_TAB),
            """"key":"ArrowLeft"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_LEFT),
            """"key":"enter","modifiers":["shift"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_ENTER, shift),
            """"key":"left","modifiers":["shift"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_LEFT, shift),
            """"key":"left","modifiers":["cmd"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_MOVE_HOME),
            """"key":"right","modifiers":["cmd","shift"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_MOVE_END, shift),
            """"key":"down","modifiers":["cmd"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_MOVE_END, ctrl),
            """"key":"backspace","modifiers":["option"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_BACKSPACE, ctrl),
            """"key":"f","modifiers":["cmd"]""" to ScreenPrimitives.key(34, ctrl),
            """"key":"c","modifiers":["ctrl"]""" to ScreenPrimitives.key(31, ctrl),
            """"key":"d","modifiers":["control"]""" to ScreenPrimitives.key(32, ctrl),
            """"key":"space"""" to ScreenPrimitives.inputCommand(" ", false),
            """"key":"a","modifiers":["shift"]""" to ScreenPrimitives.inputCommand("A", false),
            """"character":"你"""" to ScreenPrimitives.inputCommand("你", false),
        )) {
            val command = input("""{"type":"computer.press",$body}""")
            assertEquals(body, expected, command)
            // Whatever the translator emits has to pass the service's own check.
            assertTrue(body, ScreenGesture.parse(command, 1080, 1920) is ScreenGesture.Keyboard)
        }
        for (body in listOf(
            """"key":"tab","modifiers":["cmd"]""",
            """"key":"c","modifiers":["option"]""",
            """"key":"f5","modifiers":["cmd"]""",
        )) {
            assertEquals(body, "this key combination does nothing on a phone", refused("""{"type":"computer.press",$body}"""))
        }
        assertEquals("unknown modifier key", refused("""{"type":"computer.press","key":"a","modifiers":["hyper"]}"""))
    }

    @Test
    fun `repeated taps travel as one gesture`() {
        val double = parse("""{"type":"computer.click","x":320,"y":576,"count":2}""") as ScreenCommand.Input
        assertEquals(ScreenPrimitives.tap(ScreenPoint(540, 960), 2), double.command)
        assertEquals(ScreenGesture.Tap(540, 960, ScreenPrimitives.TAP_MS, 2), ScreenGesture.parse(double.command, 1080, 1920))
        for (bad in listOf(0, 4)) assertTrue(runCatching { parse("""{"type":"computer.click","count":$bad}""") }.isFailure)
        assertTrue(runCatching { parse("""{"type":"computer.click","button":"right","count":2}""") }.isFailure)
    }

    @Test
    fun `oversized text is refused with a reason instead of being cut`() {
        val limit = ScreenPrimitives.MAX_TEXT
        assertTrue(ScreenGesture.parse(input("""{"type":"computer.text","text":"${"字".repeat(limit)}"}"""), 1080, 1920) is ScreenGesture.Type)
        assertEquals("text is limited to $limit characters at a time", refused("""{"type":"computer.text","text":"${"a".repeat(limit + 1)}"}"""))
    }

    @Test
    fun `ink accepts mixed point encodings and anchors relative coordinates`() {
        val stroke =
            parse("""{"type":"computer.ink","tool":"pen2","points":["120,240",["+40","+80"],{"x":{"relative":20},"y":320}]}""")
                as ScreenCommand.Draw
        val mark = stroke.ink as SkydiveInk.Mark
        assertEquals(listOf(InkPoint(120f, 240f), InkPoint(160f, 320f), InkPoint(180f, 320f)), mark.points)
        assertEquals(SkydiveInk.Clear, (parse("""{"type":"annotations.clear"}""") as ScreenCommand.Draw).ink)
        val refused = runCatching { parse("""{"type":"computer.ink","tool":"pen2","points":["+40,+80"]}""") }.exceptionOrNull()
        assertEquals("a relative point with nothing drawn before it", (refused as SkydiveRejected).reason)
    }

    @Test
    fun `a reply is drawn from any anchor the service gives it`() {
        fun mark(body: String) = (parse(body) as ScreenCommand.Draw).ink as SkydiveInk.Mark
        mark("""{"type":"computer.ink","tool":"pen","points":["100,200","300,200"]}""")
        assertEquals(
            listOf(InkPoint(300f, 240f)),
            mark("""{"type":"computer.ink","tool":"text1","text":"Here","points":["+0,+40"]}""").points,
        )
        assertEquals(
            SkydiveInk.Mark(listOf(InkPoint(40f, 90f)), 26f, "primary", "Tap the gear"),
            mark("""{"type":"computer.ink","tool":"text1","text":"Tap the gear","points":[40,90]}"""),
        )
        assertEquals(listOf(InkPoint(12f, 34f)), mark("""{"type":"computer.ink","tool":"text","text":"Hi","x":12,"y":34}""").points)
        assertEquals("Here", mark("""{"type":"computer.ink","text":"Here","size":"medium","points":["30,90"]}""").label)
        assertEquals("Wi-Fi", mark("""{"type":"computer.ink","tool":"callout","label":"Wi-Fi","at":{"x":5,"y":6}}""").label)
        val stroke = mark("""{"type":"computer.ink","tool":"highlighter","size":90000,"points":[[-900,5000],[20,30]]}""")
        assertEquals(null, stroke.label)
        assertEquals(2304f, stroke.size)
        for ((body, reason) in listOf(
            """{"type":"computer.ink","tool":"text1","points":["1,2"]}""" to "a label without text",
            """{"type":"computer.ink","tool":"pen"}""" to "ink without points",
            """{"type":"computer.ink","tool":"pen","points":["1;2"]}""" to "a point that is not an x,y pair",
        )) {
            assertEquals(reason, (runCatching { parse(body) }.exceptionOrNull() as SkydiveRejected).reason)
        }
    }

    @Test
    fun `unplaced replies stay on screen and annotation text never becomes typing`() {
        for (body in listOf(
            """{"type":"computer.ink","tool":"text1","text":"Here","points":[]}""",
            """{"type":"computer.ink","tool":"text1","text":"Here","points":["+30,+20"]}""",
            """{"type":"computer.label","title":"Here"}""",
            """{"type":"drawing.text","text":"Here","at":"invalid"}""",
            """{"type":"annotations.text","label_text":"Here","anchor":["20","30"]}""",
        )) {
            val decoder = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920))
            val reply = (decoder.parse(Json.parseToJsonElement(body).jsonObject) as ScreenCommand.Draw).ink as SkydiveInk.Mark
            assertEquals("Here", reply.label)
            val point = reply.points.single()
            assertTrue(point.x in 0f..640f && point.y in 0f..1152f)
        }
        assertEquals(ScreenPrimitives.inputCommand("Here", false), input("""{"type":"computer.text","text":"Here"}"""))
    }

    @Test
    fun `only hangup ends the session and malformed or off screen input is refused`() {
        assertEquals(ScreenCommand.Finished, parse("""{"type":"computer.stop"}"""))
        assertEquals(ScreenCommand.Hangup, parse("""{"type":"computer.hangup"}"""))
        for (json in listOf(
            """{"type":"computer.click","x":320,"y":1152}""",
            """{"type":"computer.click","x":641,"y":42}""",
            """{"type":"computer.click","x":2}""",
            """{"type":"computer.click","button":false}""",
            """{"type":"computer.press","key":"a","modifiers":"ctrl"}""",
            """{"type":"computer.press","key":"f5"}""",
            """{"type":"computer.move","x":{"relative":15,"absolute":33}}""",
        )) {
            assertTrue(json, runCatching { parse(json) }.isFailure)
        }
    }

    @Test
    fun `local @taku zoom commands become symmetric pinch gestures inside safe bounds`() {
        val pinchCommands = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920), localActions = true)

        fun parsePinch(body: String) = pinchCommands.parse(Json.parseToJsonElement(body).jsonObject) as ScreenCommand.Input

        val zoomIn = parsePinch("""{"type":"computer.text","text":"@taku zoom in"}""")
        assertEquals("pinch", zoomIn.command.method)
        assertEquals("pinch", zoomIn.kind)
        val inVisual = zoomIn.visual as InputVisual.Pinch
        assertTrue(inVisual.zoomIn)
        val inStartSpan = hypot((inVisual.startB.x - inVisual.startA.x).toDouble(), (inVisual.startB.y - inVisual.startA.y).toDouble())
        val inEndSpan = hypot((inVisual.endB.x - inVisual.endA.x).toDouble(), (inVisual.endB.y - inVisual.endA.y).toDouble())
        assertTrue("zoom in should spread fingers apart", inEndSpan > inStartSpan * 1.9)
        // 27 mm at the 422 dpi of a Pixel 9, whose screen is as wide as this one.
        assertTrue("fingers start at $inStartSpan px", inStartSpan > 449)
        assertEquals(540, (inVisual.startA.x + inVisual.startB.x) / 2)
        assertEquals(960, (inVisual.startA.y + inVisual.startB.y) / 2)

        val zoomOut = parsePinch("""{"type":"computer.text","text":"@taku zoom out 160,288 large"}""")
        val outVisual = zoomOut.visual as InputVisual.Pinch
        assertFalse(outVisual.zoomIn)
        assertEquals(160, pinchCommands.x)
        assertEquals(288, pinchCommands.y)
        val outStartSpan = hypot((outVisual.startB.x - outVisual.startA.x).toDouble(), (outVisual.startB.y - outVisual.startA.y).toDouble())
        val outEndSpan = hypot((outVisual.endB.x - outVisual.endA.x).toDouble(), (outVisual.endB.y - outVisual.endA.y).toDouble())
        assertTrue("zoom out should bring fingers together", outStartSpan > outEndSpan * 2.4)
        assertEquals(
            400,
            zoomOut.command.params
                .getValue("duration")
                .jsonPrimitive.int,
        )
        for (point in listOf(outVisual.startA, outVisual.endA, outVisual.startB, outVisual.endB)) {
            assertTrue("x=${point.x} stays inside safe margin", point.x in 65..1015)
            assertTrue("y=${point.y} stays inside safe margin", point.y in 115..1805)
        }

        val edgeZoom = parsePinch("""{"type":"computer.text","text":"@taku zoom in 40 576 small"}""")
        val edgeVisual = edgeZoom.visual as InputVisual.Pinch
        assertEquals(
            300,
            edgeZoom.command.params
                .getValue("duration")
                .jsonPrimitive.int,
        )
        for (point in listOf(edgeVisual.startA, edgeVisual.endA, edgeVisual.startB, edgeVisual.endB)) {
            assertTrue("x=${point.x} stays inside safe margin", point.x in 65..1015)
            assertTrue("y=${point.y} stays inside safe margin", point.y in 115..1805)
        }
    }

    @Test
    fun `malformed @taku requests fail locally without typing while normal text still types`() {
        val pinchCommands = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920), localActions = true)
        for (bad in listOf(
            "@taku",
            "@taku unknown",
            "@taku zoom",
            "@taku zoom in 100",
            "@taku zoom in 999,500",
            "@taku zoom in 100,200 extra",
            "@taku zoom in small large",
        )) {
            val json = Json.parseToJsonElement("""{"type":"computer.text","text":"$bad"}""").jsonObject
            assertTrue(bad, runCatching { pinchCommands.parse(json) }.exceptionOrNull() is SkydiveRejected)
        }
        val handle = Json.parseToJsonElement("""{"type":"computer.text","text":"@takuuser"}""").jsonObject
        assertFalse(pinchCommands.needsFrame(handle))
        assertEquals(ScreenPrimitives.inputCommand("@takuuser", false), (pinchCommands.parse(handle) as ScreenCommand.Input).command)

        // Without local actions @taku is ordinary text.
        val literal = Json.parseToJsonElement("""{"type":"computer.text","text":"@taku zoom in"}""").jsonObject
        assertFalse(commands.needsFrame(literal))
        assertEquals(ScreenPrimitives.inputCommand("@taku zoom in", false), (commands.parse(literal) as ScreenCommand.Input).command)
    }

    @Test
    fun `handoff addresses one concrete device and rejects nested commands and unbounded payloads`() {
        val local = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920), localActions = true)
        fun parse(text: String) = local.parse(JsonObject(mapOf("type" to JsonPrimitive("computer.text"), "text" to JsonPrimitive(text))))
        assertEquals(ScreenCommand.Devices, parse("@taku devices"))
        assertEquals(ScreenCommand.Handoff("mac", "", ""), parse("@taku handoff Mac"))
        assertEquals(ScreenCommand.Handoff("mac", "Codex", ""), parse("@taku handoff MAC open Codex"))
        assertEquals(ScreenCommand.Handoff("mac", "", "整理我的表格"), parse("@taku handoff mac 整理我的表格"))
        assertEquals(ScreenCommand.Handoff("pixel-1a2b", "相機", ""), parse("@taku handoff Pixel-1A2B open 相機"))
        assertEquals(ScreenCommand.Handoff("8300", "", "继续工作"), parse("@taku handoff 8300 继续工作"))
        // The user's own name for a device is its number: 切到 1 号.
        assertEquals(ScreenCommand.Handoff("1", "", ""), parse("@taku handoff 1"))
        assertEquals(ScreenCommand.Handoff("0", "", "继续整理表格"), parse("@taku handoff 0 继续整理表格"))
        assertEquals(ScreenCommand.Handoff("3", "Codex", ""), parse("@taku handoff 3 open Codex"))
        for (input in listOf(
            "@taku devices all", "@taku handoff laptop", "@taku handoff 4", "@taku handoff 12", "@taku handoff -1", "@taku handoff 1号", "@taku handoff mac open", "@taku handoff pixel-ab",
            "@taku handoff all", "@taku handoff pixel-12ab-34cd", "@taku handoff pixel:3333",
            "@taku handoff mac @TAKU say hi", "@taku handoff mac open Notes\nCalculator",
            "@taku handoff mac open ${"x".repeat(81)}", "@taku handoff mac ${"x".repeat(1501)}",
        )) {
            assertTrue(input, runCatching { parse(input) }.exceptionOrNull() is SkydiveRejected)
        }
    }

    @Test
    fun `live actions explain placement and non-destructive close`() {
        val actions = SkydivePrompts.LIVE_ACTIONS
        assertTrue(actions.contains("@taku panel edit REQUEST") && actions.contains("@taku panel remove"))
        assertTrue(actions.contains("@taku panel undo"))
        assertTrue(actions.contains("@taku panel close"))
        assertTrue(actions.contains("preserving the card"))
        assertTrue(actions.contains("@taku panel done = when the user says it is finished"))
        assertTrue(actions.contains("presses queue while logic attaches"))
    }

    @Test
    fun `ordinary sessions do not advertise handoff`() {
        fun instructions(paired: Boolean) = SkydivePrompts.context(
            SkydiveDisplay(640, 1152, 1080, 1920), SkydiveSignaling.Replies.OVERLAY,
            SkydiveAbilities(localActions = true, handoff = paired),
        )
        val paired = instructions(true)
        assertTrue(paired.contains("@taku handoff 1"))
        // Said once, plainly: a spoken number switches at once, with no question back.
        assertTrue(paired.contains("切到N号") && paired.contains("换到N号") && paired.contains("switch to N") && paired.contains("device N"))
        assertTrue(paired.contains("at once") && paired.contains("no confirmation"))
        assertTrue(paired.contains("mac, 8300, pixel-xxxx"))
        assertFalse(instructions(false).contains("@taku handoff"))
    }

    @Test
    fun `local requests keep the user's wording and say what is missing`() {
        val local = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920), localActions = true)

        fun json(text: String) = JsonObject(mapOf("type" to JsonPrimitive("computer.text"), "text" to JsonPrimitive(text)))

        fun refusal(text: String) = (runCatching { local.parse(json(text)) }.exceptionOrNull() as? SkydiveRejected)?.reason

        assertEquals(ScreenCommand.Open("小红书"), local.parse(json("@taku open 小红书")))
        assertEquals(ScreenCommand.Say("已经打开 YouTube 了。"), local.parse(json(" @Taku Say  已经打开 YouTube 了。 ")))
        val prompt = "查一下 Pixel 9 的价格，\n按 USD 列出来"
        assertEquals(ScreenCommand.Task(prompt), local.parse(json("@taku task $prompt")))
        assertEquals(ScreenCommand.Look(ScreenPoint(100, 200)), local.parse(json("@taku look 100,200")))
        assertEquals(ScreenCommand.Look(ScreenPoint(100, 200)), local.parse(json("@taku look")))
        assertEquals(
            ScreenCommand.Look(ScreenPoint(7, 8)),
            local.parse(Json.parseToJsonElement("""{"type":"computer.inspect","x":7,"y":8}""").jsonObject),
        )

        assertEquals(ScreenCommand.Panel(PanelAsk.Write("番茄钟，25 分钟，\n可以开始和暂停", fresh = false)), local.parse(json("@taku panel 番茄钟，25 分钟，\n可以开始和暂停")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Write("save 按钮改成绿色", fresh = false)), local.parse(json("@taku panel save 按钮改成绿色")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Write("番茄钟", fresh = true)), local.parse(json("@taku panel new 番茄钟")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Done), local.parse(json("@taku panel done")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("remove")), local.parse(json("@taku panel remove")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("place","feed")), local.parse(json("@taku panel place feed")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("edit","放大时钟")), local.parse(json("@taku panel edit 放大时钟")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("create","番茄钟","page")), local.parse(json("@taku panel create --placement=page 番茄钟")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("create","feed 天气")), local.parse(json("@taku panel create feed 天气")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("create","page title")), local.parse(json("@taku panel create page title")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("create","天气","feed")), local.parse(json("@taku panel create --placement=feed 天气")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Operation("create","番茄钟")), local.parse(json("@taku panel create 番茄钟")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Done), local.parse(json("@taku panel Save")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Undo), local.parse(json("@taku panel undo")))
        assertEquals(ScreenCommand.Panel(PanelAsk.Close), local.parse(json(" @taku  panel  close ")))
        assertEquals("@taku panel needs what the panel should show, or undo or close", refusal("@taku panel"))
        assertEquals("@taku panel is limited to 1000 characters", refusal("@taku panel ${"a".repeat(1_001)}"))
        assertFalse(local.needsFrame(json("@taku panel 番茄钟")))
        fun panel(text: String) = (local.parse(json("@taku panel $text")) as ScreenCommand.Panel).ask
        assertEquals(PanelAsk.Operation("edit", "把字放大", card = "天气 预报"), panel("edit --card=\"天气 预报\" 把字放大"))
        assertEquals(PanelAsk.Operation("edit", "把字放大", card = "天气"), panel("edit --card=天气 把字放大"))
        assertEquals(PanelAsk.Operation("remove", card = "天气"), panel("remove --card=“天气”"))
        assertEquals(PanelAsk.Operation("place", "feed", card = "天气"), panel("place --card=「天气」 feed"))
        assertEquals(PanelAsk.Operation("action", "add", card = "天气"), panel("action --card=\"天气\" add"))
        assertEquals(PanelAsk.Operation("undo", card = "天气"), panel("undo --card=\"天气\""))
        assertEquals(PanelAsk.Operation("done", card = "天气"), panel("done --card=\"天气\""))
        assertEquals(PanelAsk.Write("把字放大", card = "天气"), panel("--card=\"天气\" 把字放大"))
        for (misplaced in listOf("edit 把字放大 --card=\"天气\"", "remove 天气 --card=天气", "place feed --card=\"天气\"", "把字放大 --card=\"天气\"", "edit --card \"天气\" 把字放大", "edit --card=\"天气\" --card=\"股票\" 把字放大")) {
            assertEquals(misplaced, "--card=\"TITLE\" goes right after the verb, once: @taku panel edit --card=\"TITLE\" REQUEST", refusal("@taku panel $misplaced"))
        }
        assertEquals("--card is for edit, remove, place, action, undo and done", refusal("@taku panel create --card=\"天气\" 番茄钟"))
        assertEquals("--card needs the title of a card", refusal("@taku panel remove --card=\"\""))
        assertEquals("panel operation needs a valid argument", refusal("@taku panel edit --card=\"天气\""))

        fun home(text: String) = (local.parse(json("@taku home $text")) as ScreenCommand.Home).ask
        assertEquals(HomeAsk.Move("微信", 2, null), home("move 微信 to page 2"))
        assertEquals(HomeAsk.Move("Google Maps", null, "相机"), home("Move \"Google Maps\" before 相机"))
        assertEquals(HomeAsk.Group(listOf("滴滴", "携程", "Google Maps"), "出行"), home("group 滴滴, 携程，Google Maps as 出行"))
        assertEquals(HomeAsk.Group(listOf("滴滴", "携程"), null), home("group 滴滴、携程"))
        assertEquals(HomeAsk.Group(listOf("相机"), "出行"), home("group 相机 as 出行"))
        assertEquals(HomeAsk.Ungroup("出行"), home("ungroup 出行"))
        assertEquals(HomeAsk.Rename("出行", "旅行"), home("rename 出行 to 旅行"))
        assertEquals(HomeAsk.Hide("备忘录"), home("hide 备忘录"))
        assertEquals(HomeAsk.Show("备忘录"), home("show 备忘录"))
        assertEquals(HomeAsk.Uninstall("滴滴"), home("uninstall 滴滴"))
        assertEquals(HomeAsk.Panel("东京行程", null, first = true), home("panel 东京行程 first"))
        assertEquals(HomeAsk.Panel("东京行程", null), home("panel 东京行程 Last"))
        assertEquals(HomeAsk.Panel("番茄钟", "东京行程"), home("panel 番茄钟 before 东京行程"))
        assertEquals("@taku home move needs \"to page N\" or \"before NAME\" at the end", refusal("@taku home move 微信"))
        assertEquals("@taku home group needs two or more apps separated by commas", refusal("@taku home group 微信"))
        assertEquals("@taku home rename needs FOLDER to NAME", refusal("@taku home rename 出行"))
        assertEquals("@taku home panel needs first, last or \"before TITLE\" at the end", refusal("@taku home panel 番茄钟"))
        assertEquals("@taku home hide needs a name of at most 80 characters", refusal("@taku home hide"))
        assertEquals("unknown @taku home command", refusal("@taku home tidy"))
        assertFalse(local.needsFrame(json("@taku home move 微信 to page 2")))

        assertEquals(ScreenCommand.Recall(5), local.parse(json("@taku recall")))
        assertEquals(ScreenCommand.Recall(10), local.parse(json("@taku recall 10")))
        assertEquals(ScreenCommand.Recall(3), local.parse(json("@taku recall 3 minutes")))
        assertEquals("@taku recall takes a number of minutes from 1 to 60", refusal("@taku recall 90"))
        assertEquals("@taku recall takes a number of minutes from 1 to 60", refusal("@taku recall soon"))

        assertEquals("@taku open needs an app name", refusal("@taku open"))
        assertEquals("@taku say needs the words to speak", refusal("@taku say "))
        assertEquals("@taku task needs a prompt", refusal("@taku task"))
        assertEquals("@taku say is limited to 1000 characters", refusal("@taku say ${"a".repeat(1_001)}"))
        assertEquals("off-screen @taku look point", refusal("@taku look 640,10"))
        assertEquals("@taku look needs one x,y point", refusal("@taku look 1,2,3"))
        assertEquals("unknown @taku command", refusal("@taku opens Maps"))

        assertTrue(local.isSpeech(json("@taku say hi")))
        assertFalse(local.isSpeech(json("say hi")))
        assertTrue(local.needsFrame(json("@taku zoom in")))
        for (text in listOf("@taku say hi", "@taku open Maps", "@taku task x", "@taku look 1,2", "hello")) assertFalse(text, local.needsFrame(json(text)))
    }
}
