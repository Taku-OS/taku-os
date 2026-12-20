package org.agentos.live.handoff

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class HandoffJournalTest {
    @Test fun keepsTheNewestAndLeavesOutWhatIsUnknown() {
        var time = 1_000L
        val journal = HandoffJournal(keep = 3) { time++ }
        repeat(5) { journal.note("state", "n" to it, "why" to null) }
        val recent = journal.recent()
        assertEquals(3, recent.length())
        assertEquals(listOf(2, 3, 4), (0 until 3).map { recent.getJSONObject(it).getInt("n") })
        assertFalse(recent.getJSONObject(0).has("why"))
        assertEquals("1970-01-01T00:00:01.002Z", recent.getJSONObject(0).getString("at"))
        assertEquals(1, journal.recent(1).length())
    }

    @Test fun aLongValueCannotCarryATask() {
        val journal = HandoffJournal()
        journal.note("x", "app" to "a".repeat(5_000))
        assertEquals(120, journal.recent().getJSONObject(0).getString("app").length)
    }

    @Test fun identifiersAreShortened() {
        assertEquals("921f", HandoffJournal.short("921f59be-59d0-45b0-ae72-1703f538910d"))
        assertEquals("mac", HandoffJournal.short("mac"))
        assertNull(HandoffJournal.short(""))
        assertNull(HandoffJournal.short(null))
    }

    @Test fun theFileRotatesAndLogcatSeesEveryLine() {
        val directory = Files.createTempDirectory("handoff-journal").toFile()
        try {
            val printed = mutableListOf<String>()
            val journal = HandoffJournal()
            journal.attach(directory, { printed += it }) { it.run() }
            val filler = "x".repeat(100)
            repeat(6_000) { journal.note("state", "n" to it, "pad" to filler) }
            assertEquals(6_000, printed.size)
            val file = File(directory, HandoffJournal.FILE)
            val old = File(directory, HandoffJournal.OLD)
            assertTrue(old.isFile)
            assertTrue(file.length() <= HandoffJournal.MAX_BYTES + 400)
            assertTrue(old.length() <= HandoffJournal.MAX_BYTES + 400)
            assertTrue(file.readLines().last().contains("\"n\":5999"))
            assertEquals(setOf(HandoffJournal.FILE, HandoffJournal.OLD), directory.list()!!.toSet())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun aSessionCanListenAndStop() {
        val journal = HandoffJournal()
        val seen = mutableListOf<String>()
        val stop = journal.listen { seen += it.getString("kind") }
        journal.note("commit")
        stop()
        journal.note("stop")
        assertEquals(listOf("commit"), seen)
    }
}
