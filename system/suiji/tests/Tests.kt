package org.agentos.suiji

import java.nio.file.Files
import java.time.LocalDate

fun main() {
    val a = Line(0, MIN, "甲".repeat(50))
    val b = Line(3*MIN, 4*MIN, "乙".repeat(50))
    val c = b.copy(start = b.start-1)
    check(Cutting.talks(listOf(a,b)).size == 2)
    check(!Cutting.talks(listOf(c,a)).single().fragment)
    check(Cutting.talks(listOf(a.copy(text="甲".repeat(150)))).single().fragment)
    check(Cutting.talks(listOf(a,c.copy(text="乙".repeat(49)))).single().fragment)
    check(Cutting.talks(listOf(a,c.copy(call=true))).last().call)
    val long = Cutting.talks((0..90).map { a.copy(start=it*MIN,end=(it+1)*MIN) })
    check(long.map { it.lines.size } == listOf(90,1))
    check(long.first().note.citations.flatten().all { it in 0..89 })
    val spans = listOf(Segment("a",0,MIN), Segment("b",3*MIN,4*MIN))
    check(Cutting.gaps(spans,emptyList(),5*MIN).single().end == 3*MIN)
    check(Cutting.gaps(spans,listOf(Event(MIN,"paused"), Event(3*MIN,"resumed")),5*MIN).single().reason == "已暫停")
    check(Cutting.gaps(emptyList(),listOf(Event(50,"gap")),70).single().end == 70L)
    for (word in listOf("甘 特 圖","甘錯圖","甘特","甘特大圖","甘特圖"))
        check(Keyword(word).matches("找甘 特圖了"))
    check(Keyword("甘特圖").matches("找甘圖了"))
    check(Keyword("demo").matches("Demo"))
    check(!Keyword("甘特圖").matches("天氣好"))
    check(!Keyword("   ").matches("空白"))
    val folder = Files.createTempDirectory("suiji").toFile()
    try {
        val store = Store(folder)
        val date = LocalDate.of(2026,12,21)
        val old = date.minusMonths(3)
        val journal = Journal(date,listOf(a,c),spans,listOf(Event(5,"started")))
        store.save(journal)
        store.save(journal.copy(lines=listOf(c),segments=emptyList()))
        val punctuated = "甘特圖，demo 準備好了嗎？OK！"
        store.save(Journal(old,listOf(a.copy(text=punctuated))))
        val reopened = Store(folder)
        check(reopened.days() == listOf(date,old))
        check(reopened.read(old).talks.single().lines.single().text == punctuated)
        check(reopened.read(date) == journal)
        check(reopened.search("甘 特圓").single().date == old)
        check(reopened.read(date).cards.single().note == journal.cards.single().note)
    } finally { folder.deleteRecursively() }
    summaryTests()
    println("PASS cutting, gaps, fuzzy search, journal replay and persistence")
}

private fun summaryTests() {
    val root = Files.createTempDirectory("suiji-notes").toFile()
    try {
        var since = 100L
        val writer = Summaries(root.resolve("notes")) { since }
        val lines = listOf(Line(200,600,"下週是否先測試？".repeat(9)),Line(700,900,"流程尚未決定。".repeat(8)))
        val date = LocalDate.of(2026,12,21)
        val db = Store(root.resolve("journal"),writer)
        db.save(Journal(date,lines))
        val talk = db.read(date).cards.single()
        val closed = talk.end + 2*MIN
        var calls=0
        val send: (org.json.JSONObject) -> org.json.JSONObject = { body ->
            calls++
            val input = org.json.JSONArray(body.getJSONArray("messages").getJSONObject(1).getString("content"))
            check(input.length()==2 && input.getString(0)==lines.first().text)
            check(!body.getJSONObject("provider").getBoolean("allow_fallbacks"))
            org.json.JSONObject("""{"title":"流程討論","gist":"測試流程尚未決定。","lines":[0,1]}""")
        }
        check(!writer.generate(talk,closed-1,send))
        since=201
        check(!writer.generate(talk,closed,send)) // already underway when enabled
        since=0
        check(!writer.generate(talk,closed,send))
        since=100
        check(!writer.generate(talk.copy(fragment=true),closed,send))
        check(writer.generate(talk,closed,send))
        val reopened = Summaries(root.resolve("notes")) { since }
        check(!reopened.generate(talk,closed+DAY,send) && calls==1)
        val note = reopened.write(lines)
        check(note.gist=="測試流程尚未決定。" && note.citations.single()==listOf(0,1))
        check(db.search("測試流程").isNotEmpty())
        since=0
        check(db.read(date).cards.single().note==Extracts.write(lines))
        since=500
        check(reopened.write(lines)==note)
        check(reopened.write(lines.reversed()).gist.isEmpty())
        check(reopened.write(lines.map { it.copy(text="改口") }).gist.isEmpty())
        val failed = talk.copy(lines=lines.map { it.copy(start=it.start+1000,end=it.end+1000) })
        check(runCatching { writer.generate(failed,closed+DAY) { error("offline") } }.isFailure)
        check(!writer.generate(failed,closed+DAY,send) && calls==1)
        check(writer.write(failed.lines).gist.isEmpty())
        for (refs in listOf("[]","[-1]","[2]","[1,1]","[0.2]","[\"1\"]")) {
            val bad = org.json.JSONObject("""{"title":"摘要","gist":"摘要。","lines":$refs}""")
            check(runCatching { SummaryFormat.parse(bad,2) }.isFailure)
        }
        val valid = send(SummaryFormat.payload(lines))
        check(runCatching { SummaryFormat.parse(valid.put("title","太".repeat(15)),2) }.isFailure)
        check(runCatching { SummaryFormat.parse(valid.put("title","短").put("gist","一句。兩句。"),2) }.isFailure)
        println("PASS opt-in boundary, closure, citations, store cache, offline fallback, no repeated disclosure")
    } finally { root.deleteRecursively() }
}
