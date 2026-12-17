package org.agentos.live.local

import org.agentos.live.auth.str
import org.agentos.live.control.ScreenOutline
import org.agentos.live.local.Screens.outline
import org.agentos.live.local.Screens.question
import org.agentos.live.local.Screens.row
import org.agentos.live.qwen.QwenDialog
import org.agentos.live.qwen.QwenTools
import org.agentos.live.skydive.SkydiveDisplay
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalJudgeTest {
    private val tools = QwenTools(SkydiveDisplay(500, 1_000, 1_000, 2_000))
    private val apps = setOf("微信", "时钟")
    private val judge = LocalJudge(tools, isApp = { it in apps })

    private val display = outline(row(0, "深色主题", on = false), row(1, "字体大小"), row(2, "自动调节亮度", on = true))

    /** "tap 深色主题", or null when the model has to decide. */
    private fun shortcut(
        request: String,
        screen: ScreenOutline? = display,
        vararg steps: String,
    ) = judge.shortcut(judge.part(question(request, screen, *steps)))?.let(::told)

    private fun told(answer: JsonObject): String {
        val way = answer["point"]?.toString().orEmpty() + answer["to"]?.toString().orEmpty()
        return listOfNotNull(answer.str("action"), answer.str("text")?.ifEmpty { null } ?: way.ifEmpty { null }).joinToString(" ")
    }

    private fun check(
        written: String,
        request: String,
        screen: ScreenOutline? = display,
        vararg steps: String,
    ): String {
        val question = judge.part(question(request, screen, *steps))
        return told(judge.check(checkNotNull(LocalAction.read(written, screen)), question))
    }

    private val up = "swipe [500,720][500,300]"

    @Test fun whatLeavesNothingToThinkAboutIsDoneAtOnce() {
        val orders =
            mapOf(
                "返回" to "press_key back",
                "请返回上一页。" to "press_key back",
                "回到桌面吧" to "press_key home",
                "往下滑一下" to up,
                "往下翻一页" to up,
                "往上翻" to "swipe [500,300][500,720]",
                "打开微信" to "open_app 微信",
                "打开字体大小" to "tap 字体大小",
                "点一下“字体大小”" to "tap 字体大小",
                "进入字体大小页面" to "tap 字体大小",
                "打开深色主题" to "tap 深色主题",
                "把深色主题打开" to "tap 深色主题",
                "关掉自动调节亮度" to "tap 自动调节亮度",
                "找到字体大小" to "circle 字体大小",
            )
        for ((order, action) in orders) assertEquals(order, action, shortcut(order))
    }

    @Test fun whatNeedsThoughtIsLeftToTheModel() {
        for (order in listOf("这是什么页面？", "往上滑", "打开电池", "把字调大一点", "点第二个", "关掉字体大小", "输入你好", "给妈妈发消息")) {
            assertNull(order, shortcut(order))
        }
        assertNull("no list of the controls", shortcut("打开字体大小", screen = null))
        assertEquals("needs no list", "press_key back", shortcut("返回", screen = null))
    }

    @Test fun twoControlsOfOneNameAreNotGuessed() {
        assertNull(shortcut("点收藏", outline(row(0, "收藏"), row(1, "收藏"))))
    }

    @Test fun aSwitchIsNotTurnedTheWrongWay() {
        assertEquals("say “自动调节亮度”已经是开着的。", shortcut("打开自动调节亮度"))
        assertEquals("say “深色主题”已经是关着的。", shortcut("把深色主题关掉"))
    }

    @Test fun onePressEndsTheOrder() {
        assertEquals("press_key back", shortcut("返回"))
        assertEquals("done", shortcut("返回", display, "press_key back"))
        assertEquals("tap 字体大小", shortcut("打开字体大小"))
        assertNull("nothing happened, the model shall look", shortcut("打开字体大小", display, "tap 字体大小${QwenDialog.UNMOVED}"))
    }

    @Test fun whatTheFenceRefusedIsTriedAgain() {
        val failed = "tap 字体大小${QwenDialog.FAILED}"
        shortcut("打开字体大小")
        assertEquals("tap 字体大小", shortcut("打开字体大小", display, failed))
        assertEquals("tap 字体大小", shortcut("打开字体大小", display, failed, failed))
        assertEquals("tap 字体大小", shortcut("打开字体大小", display, failed, failed, failed))
        assertNull(shortcut("打开字体大小", display, failed, failed, failed, failed))
    }

    @Test fun thePageThatIsOpenNeedsNoTap() {
        val titled = outline(row(0, "显示", words = true), row(1, "深色主题", on = false))
        assertEquals("done", shortcut("打开显示设置", titled))
        // The words further down are only words.
        assertNull(shortcut("打开显示设置", outline(row(0, "返回按钮"), row(8, "显示", words = true))))
    }

    @Test fun aLongRequestGoesOneStepAtATime() {
        val both = "打开字体大小，然后把深色主题打开"
        val first = judge.part(question(both, display))
        assertEquals("打开字体大小", first.request)
        assertEquals("tap 字体大小", told(judge.shortcut(first)!!))
        val after = question(both, display, "tap 字体大小")
        val done = judge.shortcut(judge.part(after))!!
        assertEquals("done", told(done))
        assertTrue(judge.goesOn(done, after))
        val second = judge.part(after)
        assertEquals("把深色主题打开", second.request)
        assertEquals("打开字体大小", second.earlier)
        assertEquals(emptyList<String>(), second.steps)
        assertEquals("tap 深色主题", told(judge.shortcut(second)!!))
        val end = question(both, display, "tap 字体大小", "tap 深色主题")
        assertFalse(judge.goesOn(judge.shortcut(judge.part(end))!!, end))
    }

    @Test fun aPartThatIsTrueAlreadyTakesNoStep() {
        val titled = outline(row(0, "显示", words = true), row(1, "深色主题", on = false))
        val both = question("打开显示设置，然后打开深色主题", titled)
        val done = judge.shortcut(judge.part(both))!!
        assertEquals("done", told(done))
        assertTrue(judge.goesOn(done, both))
        assertEquals("tap 深色主题", told(judge.shortcut(judge.part(both))!!))
    }

    @Test fun whatIsToBeWrittenIsNotTakenApart() {
        val message = "给妈妈发消息说先吃饭，然后打开电视"
        assertEquals(message, judge.part(question(message)).request)
    }

    @Test fun itMeansWhatWasTouchedLast() {
        judge.remember(judge.shortcut(judge.part(question("打开深色主题", display)))!!)
        val on = outline(row(0, "深色主题", on = true), row(1, "字体大小"))
        assertEquals("tap 深色主题", shortcut("再关掉它", on))
        judge.remember(judge.shortcut(judge.part(question("找到字体大小", on)))!!)
        assertEquals("tap 字体大小", shortcut("点进去", on))
    }

    @Test fun typingNeedsACursor() {
        val empty = outline(row(0, "搜索设置"), row(1, "电池"))
        val ready = outline(row(0, "搜索", field = true, focused = true))
        assertEquals("type_text 95588", shortcut("输入 95588", ready))
        assertNull(shortcut("输入 95588", empty))
        assertEquals("tap 搜索设置", check("""{"action":"type_text","text":"字体"}""", "搜索 字体", empty))
        assertEquals("type_text 字体", check("""{"action":"type_text","text":"字体"}""", "搜索 字体", ready))
    }

    @Test fun talkInsteadOfActionBecomesALookFurtherDown() {
        val say = """{"action":"say","text":"我没有找到电池"}"""
        assertEquals(up, check(say, "打开电池"))
        assertEquals("at the end of the page it may say so", "say 我没有找到电池", check(say, "打开电池", display, "swipe向上${QwenDialog.UNMOVED}"))
        assertEquals("a question", "say 我没有找到电池", check(say, "电池还剩多少？"))
        assertEquals(up, check("""{"action":"tap","x":500,"y":75}""", "打开电池", outline(row(0, "搜索设置"), row(1, "蓝牙"))))
    }

    @Test fun theQuestionIsNoAnswer() {
        assertEquals("say 这个我看不出来。", check("""{"action":"say","text":"闹钟音量是多少？"}""", "闹钟音量是多少"))
    }

    @Test fun aMarkGoesWhereTheNameIs() {
        assertEquals("circle 字体大小", check("""{"action":"circle","x":500,"y":75,"text":"字体大小"}""", "圈出字体大小"))
        val circle = """{"action":"circle","x":500,"y":75,"text":"电池"}"""
        assertEquals("nothing here is called that", up, check(circle, "圈出电池"))
        assertEquals("say 这一页上没有找到“电池”。", check(circle, "圈出电池", display, "swipe向上${QwenDialog.UNMOVED}"))
        assertEquals("the apps say nothing about this screen", "circle 电池", check(circle, "圈出电池", null))
    }

    @Test fun itDoesNotGoOnAfterItIsDone() {
        val back = """{"action":"press_key","text":"back"}"""
        assertEquals("press_key back", check(back, "退两层看看"))
        assertEquals("done", check(back, "我想退出去", display, "press_key back"))
        assertEquals("press_key back", check(back, "往回退两次", display, "press_key back"))
        assertEquals("done", check(back, "往回退两次", display, "press_key back", "press_key back"))
        val swipe = """{"action":"swipe","direction":"up"}"""
        assertEquals(up, check(swipe, "一直往下翻到底", display, "swipe向上", "swipe向上"))
        assertEquals("done", check(swipe, "一直往下翻到底", display, "swipe向上", "swipe向上${QwenDialog.UNMOVED}"))
        assertEquals("say 已经到头了，没有找到。", check(swipe, "有没有电池", display, "swipe向上", "swipe向上${QwenDialog.UNMOVED}"))
        val tap = """{"action":"tap","x":500,"y":75}"""
        assertEquals("a switch would go back", "done", check(tap, "我要护眼", display, "tap 深色主题"))
    }

    @Test fun nextMayBePressedAgain() {
        val pages = outline(row(0, "下一步"), row(1, "跳过"))
        assertEquals("tap 下一步", check("""{"action":"tap","x":500,"y":75}""", "帮我走完这个向导", pages, "tap 下一步"))
    }

    @Test fun goingInCirclesEnds() {
        val steps = (1..4).flatMap { listOf("tap 深色主题", "press_key back") }.toTypedArray()
        assertTrue(check("""{"action":"tap","x":500,"y":75}""", "帮我护眼", display, *steps).startsWith("say 我在同样的几步"))
    }

    @Test fun whatCannotBeTakenBackIsAskedFirst() {
        val mail = outline(row(0, "发送"), row(1, "删除邮件"), row(2, "归档"))
        val second = """{"action":"tap","x":500,"y":125}"""
        assertTrue(check(second, "处理一下这封邮件", mail).startsWith("say 要点“删除邮件”吗？"))
        assertEquals("tap 删除邮件", check(second, "把这封邮件删掉", mail))
        assertTrue(check("""{"action":"tap","x":500,"y":75}""", "看看这封邮件", mail).startsWith("say 要点“发送”吗？"))
    }

    @Test fun theLogTellsWhoDecided() {
        assertEquals("phone", judge.shortcut(judge.part(question("返回", display)))!!.str("by"))
        val question = judge.part(question("打开电池", display))
        val better = judge.check(LocalAction.read("""{"action":"say","text":"没有"}""", display)!!, question)
        assertEquals("say 没有", better.str("instead_of"))
        assertNull(judge.check(LocalAction.read("""{"action":"wait"}""", display)!!, question).str("instead_of"))
    }

    @Test fun spokenWordsAreMendedAndTypedOnesAreNot() {
        val asked = mutableListOf<List<String>>()
        val judge =
            LocalJudge(tools, isApp = { false }) { heard, names ->
                asked += names
                heard.replace("自体", "字体")
            }
        assertEquals("打开自体大小", judge.part(question("打开自体大小", display)).request)
        assertTrue(asked.isEmpty())
        assertEquals("打开字体大小", judge.part(question("打开自体大小", display), spoken = true).request)
        assertTrue("字体大小" in asked.first())
        assertEquals("what is to be written stays", "输入自体", judge.part(question("输入自体", display), spoken = true).request)
    }

}
