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
        store.save(Journal(old,listOf(a.copy(text="甘特圖"))))
        val reopened = Store(folder)
        check(reopened.days() == listOf(date,old))
        check(reopened.read(date) == journal)
        check(reopened.search("甘 特圓").single().date == old)
        check(reopened.read(date).cards.single().note == journal.cards.single().note)
    } finally { folder.deleteRecursively() }
    println("PASS cutting, gaps, fuzzy search, journal replay and persistence")
}
