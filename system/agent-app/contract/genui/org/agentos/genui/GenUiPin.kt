package org.agentos.genui

import org.json.JSONObject

/**
 * The pill a Feed card becomes when the user pins it: a short name, a value where there is one, and a glyph of
 * Home's (`PixelGlyphs`). The Agent may say them; what it leaves out is told from what the card is for.
 * TakuAssistant names the cards it publishes with this, and Home the ones it holds from before that.
 */
object GenUiPin {
    /** Home's limits, see `FeedCard.parsePin`. */
    private const val MAX_LABEL = 24
    private const val MAX_VALUE = 12
    /** A pill is read at a glance: as wide as ten Chinese characters or twenty Latin ones. */
    private const val LABEL_WIDTH = 20
    private const val ANY_CARD = "spark"
    /** The name of a Chinese card of which nothing shorter than a sentence can be told. */
    private const val ANY_CHINESE_CARD = "卡片"
    private val CHINESE = '\u4e00'..'\u9fff'

    /** By the first that fits, so what a card does comes before what it is about: a budget for a trip is a budget. */
    private val SUBJECTS = listOf(
        "timer" to Regex("番茄钟|计时|倒计时|秒表|专注|\\b(?:pomodoro|timer|countdown|stopwatch|focus)\\b"),
        "wallet" to Regex("预算|记账|账单|花费|花销|开销|支出|费用|储蓄|汇率|股票|\\b(?:budget|expenses?|spending|bills?|savings?|finances?|stocks?)\\b"),
        "check" to Regex("习惯|打卡|\\b(?:habits?|streaks?|check-?ins?)\\b"),
        "plane" to Regex("航班|航线|机票|飞机|登机|\\b(?:flights?|airlines?|boarding)\\b"),
        "train" to Regex("高铁|火车|列车|动车|新干线|地铁|\\b(?:trains?|railway|metro|subway)\\b"),
        "car" to Regex("打车|网约车|停车|自驾|\\b(?:rides?|taxi|parking|driv(?:e|ing))\\b"),
        "moon" to Regex("睡眠|早睡|入睡|\\b(?:sleep|bedtime)\\b"),
        "dumbbell" to Regex("健身|跑步|运动|训练|步数|\\b(?:workouts?|fitness|gym|running|steps)\\b"),
        "heart" to Regex("健康|心率|血压|用药|吃药|\\b(?:health|heart|medications?|pills?)\\b"),
        "cloud" to Regex("天气|气温|降雨|\\b(?:weather|forecast|rain)\\b"),
        "cup" to Regex("咖啡|奶茶|\\b(?:coffee|tea|latte)\\b"),
        "bowl" to Regex("菜谱|食谱|早餐|午餐|晚餐|聚餐|餐厅|餐|晚饭|午饭|早饭|美食|\\b(?:recipes?|meals?|dinner|lunch|breakfast|restaurants?|food)\\b"),
        "book" to Regex("阅读|读书|书单|学习|背单词|课程|\\b(?:reading|books?|study|courses?|lessons?)\\b"),
        "music" to Regex("音乐|歌单|播放|黑胶|\\b(?:music|playlist|songs?|vinyl)\\b"),
        "bag" to Regex("购物|快递|包裹|订单|\\b(?:shopping|delivery|parcels?|packages?|orders?)\\b"),
        "trophy" to Regex("比分|比赛|赛程|球队|\\b(?:scores?|scoreboard|match(?:es)?|league|playoffs?)\\b"),
        "calendar" to Regex("日程|会议|日历|排期|提醒|\\b(?:agenda|calendar|meetings?|schedule|events?)\\b"),
        "pin" to Regex("行程|旅行|旅游|游玩|路线|酒店|地图|\\b(?:trips?|travel|itinerary|hotels?|maps?|route)\\b"),
        "list" to Regex("待办|清单|任务|\\b(?:to-?dos?|tasks?|lists?)\\b"),
        "photo" to Regex("照片|相册|\\b(?:photos?|albums?)\\b"),
        "bolt" to Regex("电量|充电|用电|\\b(?:battery|charging|energy)\\b"),
        "home" to Regex("家居|家电|洗衣机|\\b(?:smart home|washer|thermostat)\\b"),
        "sun" to Regex("日出|晴天|晴|\\b(?:sunrise|sunny|uv)\\b"),
    )
    val GLYPHS: Set<String> = SUBJECTS.mapTo(sortedSetOf(ANY_CARD, "lock", "chat")) { it.first }

    /** What follows the name of a card in a sentence about it. */
    private val AFTER_NAME = Regex("[：:；;，,。|·•（(\\[【\\n]|\\.\\s|\\s[-–—]+\\s|——")

    /** Two airports or stations by their codes, however the way between them is written. */
    private val CODED_ROUTE = Regex("(?<![A-Za-z])([A-Z]{3})\\s*(?:→|->|—|–|-|至|到|飞往|飞到|飞|\\bto\\b)\\s*([A-Z]{3})(?![A-Za-z])")
    private const val JOURNEY = "(?:航线|航班|机票|高铁|火车|列车|动车|新干线|路线)"
    /**
     * What says more of a journey right behind the place it goes to: whose it is, or of what kind. The short name of an
     * airline is none where it is only the end of a place and the beginning of a journey: "浦东航班".
     */
    private const val JOURNEY_DETAIL = "(?:的|全日空|(?:日航|国航|东航|南航|海航|厦航|川航|深航|山航|新航|亚航)(?![班线])|国泰|春秋|吉祥|乐桃|捷星|" +
        "(?:日本|中国|东方|南方|海南|厦门|四川|深圳|山东|大韩|韩亚|长荣|中华|新加坡)+(?:航空|[国东南]航(?![班线]))|直飞|往返|单程|早班|晚班|末班)"
    /** What stands before "飞" or "到" without being where a journey begins: "明天到大阪的机票", "起飞到降落". */
    private const val NO_PLACE = "[\\u4e00-\\u9fff]{0,4}(?:[今明后昨][天日早晚]|[今明后去前]年|星期|[本下这上][周月个次]|周[一二三四五六日末]|早上|上午|中午|下午|晚上|凌晨|" +
        "我的|查询|查看|预订|直飞|起飞|出发|登机|降落|抵达)"
    /** Two places a card says it goes between: "从羽田到关西的全日空航班". */
    private val NAMED_ROUTE = Regex("(?:^[从由]?|[从由])(?!$NO_PLACE)([\\u4e00-\\u9fff]{2,6}?)(?:飞往|飞到|至|到|飞|→)([\\u4e00-\\u9fff]{2,6}?)" +
        "(?=(?:$JOURNEY_DETAIL[\\u4e00-\\u9fffA-Za-z0-9 ]{0,8}?)?$JOURNEY)")
    private val JOURNEYS = setOf("plane", "train", "pin")
    /** What asks for a card and does not name it: "帮我做一个". */
    private val REQUEST = Regex("^(?:请|麻烦)?(?:帮我|给我|为我)?(?:制作|做|生成|创建|设计|写|显示|展示)一[个张款份](?!人)")
    /** What a card is and not what it is about. */
    private val KIND = Regex("的?(?:交互式?|互动)?(?:小?卡片|小组件|面板|看板)$")

    /** What [input] says about the pill, without what Home would refuse; null when that is nothing. */
    fun asked(input: JSONObject): JSONObject? {
        val pin = input.optJSONObject("pin") ?: return null
        val said = JSONObject()
        pin.optString("label").trim().takeIf { it.isNotEmpty() && it.length <= MAX_LABEL }?.let { said.put("label", it) }
        pin.optString("value").trim().takeIf { it.isNotEmpty() && it.length <= MAX_VALUE }?.let { said.put("value", it) }
        pin.optString("glyph").takeIf { it in GLYPHS }?.let { said.put("glyph", it) }
        return said.takeIf { it.length() > 0 }
    }

    /** The pin Home is given for a card that is for [purpose], of which [summary] says more. */
    fun of(asked: JSONObject?, purpose: String, summary: String): JSONObject {
        val pin = JSONObject()
            .put("label", asked?.optString("label").orEmpty().ifEmpty { shortName(purpose).ifEmpty { "Taku" } })
            .put("icon", JSONObject().put("kind", "pixel").put("glyph", asked?.optString("glyph").orEmpty().ifEmpty { glyph(purpose) ?: glyph(summary) ?: ANY_CARD }))
        asked?.optString("value")?.takeIf { it.isNotEmpty() }?.let { pin.put("value", it) }
        return pin
    }

    private fun glyph(text: String): String? = subject(text)?.first

    /** The glyph of what [text] is about, and the word that says so. */
    private fun subject(text: String): Pair<String, String>? {
        val said = text.lowercase()
        return SUBJECTS.firstNotNullOfOrNull { (glyph, words) -> words.find(said)?.let { glyph to it.value } }
    }

    /** The name [purpose] begins with. One that is too long for a pill is not cut within a Chinese phrase or a Latin word. */
    private fun shortName(purpose: String): String {
        val name = purpose.trim().replace(REQUEST, "").split(AFTER_NAME).firstOrNull { it.isNotBlank() }.orEmpty().trim()
        val coded = CODED_ROUTE.find(name) ?: CODED_ROUTE.find(purpose)?.takeIf { glyph(purpose) in JOURNEYS }
        return when {
            coded != null -> route(coded)
            // The same way to name every journey, whether or not all that is said of it would fit.
            glyph(name) in JOURNEYS -> namedRoute(name) ?: nameThatFits(name)
            else -> nameThatFits(name)
        }
    }

    private fun nameThatFits(name: String): String = when {
        fits(name) -> name
        name.any { it in CHINESE } -> chineseName(name)
        else -> wordsThatFit(name)
    }

    private fun namedRoute(name: String): String? = NAMED_ROUTE.find(name)?.let(::route)?.takeIf(::fits)

    private fun route(ends: MatchResult): String = ends.destructured.let { (from, to) -> "$from → $to" }

    /** A whole phrase of [name] that says what it is about, or else the word that does. */
    private fun chineseName(name: String): String {
        val topic = name.replace(KIND, "")
        return topic.takeIf(::fits)
            ?: namedRoute(topic)
            ?: topic.split(' ', '、').firstOrNull { it.isNotEmpty() && fits(it) && subject(it) != null }
            ?: subject(topic)?.second?.takeIf { it.length > 1 && fits(it) }
            ?: ANY_CHINESE_CARD
    }

    /** Also the words of an ID, which names a card that says nothing of itself. */
    private fun wordsThatFit(name: String): String =
        name.indices.filter { name[it] in " -_" }.map { name.substring(0, it).trim() }.lastOrNull(::fits).orEmpty()

    private fun fits(name: String) = name.isNotEmpty() && name.length <= MAX_LABEL && name.codePoints().map { if (it < 0x2E80) 1 else 2 }.sum() <= LABEL_WIDTH
}
