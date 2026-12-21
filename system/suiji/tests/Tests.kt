package org.agentos.suiji

import java.nio.file.Files
import java.time.LocalDate

fun main() {
    check(AudioCorrection.DEFAULT_RETENTION=="cap")
    check(!AudioCorrection.dueForDeletion(AudioCorrection.DEFAULT_RETENTION,Long.MAX_VALUE,7))
    check(!AudioCorrection.dueForDeletion("unknown",Long.MAX_VALUE,7))
    check(AudioCorrection.dueForDeletion("immediate",0,7))
    check(!AudioCorrection.dueForDeletion("days",7*DAY-1,7))
    check(AudioCorrection.dueForDeletion("days",7*DAY,7))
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
    layerTests()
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

private fun layerTests() {
    val root=Files.createTempDirectory("layers").toFile()
    try {
        val date=LocalDate.of(2026,12,21)
        val layers=Layers(root.resolve("derived"))
        val store=Store(root,Extracts,layers)
        val start=date.start()
        root.resolve("$date.json").writeText("""{"lines":[[$start,${start+2200},"今天不去開會",false]],"segments":[],"events":[]}""")
        val old=store.read(date).lines.single()
        check(old.model==null && old.audioState=="unknown" && old.segmentId==null)
        val line=old.copy(segmentId="one",offsetMs=0,speech=true,model="model",modelVersion="1",audioState="available")
        store.save(Journal(date,listOf(line)))
        check(store.read(date).lines.single()==line)
        val answer=org.json.JSONObject().put("text","今天不去開會。").put("confidence",0.94).put("kind","live")
        fun result(l: Line)=AudioCorrection.validate(l,answer,"0".repeat(64),start+3000)
        check(result(line.copy(speech=false))==null && result(line.copy(media=true))==null)
        check(result(line.copy(offsetMs=1))==null && result(line.copy(audioState="deleted"))==null)
        check(!Guard.accept(line.text,"今天去開會",2200,1.0))
        check(!Guard.accept(line.text,"今天不去開會！明天決定",2200,1.0))
        check(!Guard.accept("never go","nevergo",2200))
        check(!Guard.accept(line.text,line.text,2200,0.89))
        check(!Guard.accept("今天三點開會","今天五點開會",2200))
        check(Guard.accept("今天嗯下午開會","今天下午開會。",2200))
        check(!Guard.accept("計畫","計畫".repeat(50),150))
        val value=checkNotNull(result(line))
        layers.publish(line,value)
        check(runCatching { layers.publish(line,value) }.isFailure)
        layers.publish(line,Derived("今天不去開會？","text",start+3000,"v1",line.id,"text"))
        check(store.search("？").single().index==0 && store.search("。").single().index==0)
        store.save(Journal(date,listOf(line.copy(audioState="deleted"))))
        val saved=store.read(date).lines.single()
        check(saved.audioState=="deleted" && saved.text==old.text && saved.display==value)
        check(saved.cleaned?.rawId==old.id && layers.read(line.copy(segmentId="other"),true)==null)
        check(Cutting.gaps(listOf(Segment("one",1,2000,speech=true),Segment("two",6000,7000,speech=true)),
            emptyList(),8000).isEmpty())
        check(!AudioCorrection.payload("fixture").toString().contains(line.text))
        val talk=Talk(listOf(line),false,Extracts.write(listOf(line)))
        layers.clean(talk,start+1,start+3*MIN) { error("old") }
        layers.clean(talk,start,start+MIN) { error("still open") }
        layers.clean(talk,start,start+3*MIN) { org.json.JSONObject().put("17","invalid mapping") }
        layers.clean(talk,start,start+4*MIN) { error("duplicate") }
        println("PASS legacy raw, VAD, consent, rejection, immutable layers, search and eviction")
    } finally { root.deleteRecursively() }
}
