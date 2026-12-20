// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.nio.file.Files

fun main() {
    val root = Files.createTempDirectory("recording-index-test").toFile()
    try {
        val index = RecordingIndex(root)
        val first = index.begin(100)
        first.file.writeBytes(ByteArray(100))
        check(index.list().isEmpty())
        val a = index.seal(first, 200, 100)
        val second = index.begin(300,"call","mic+playback")
        second.file.writeBytes(ByteArray(200))
        val b = index.seal(second, 400, 100)
        check(index.list().map { it.id } == listOf(b.id, a.id))
        check(index.list(from = 201).single() == b)
        check(index.list(offset = 1, limit = 1).single() == a)
        check(index.updateTranscript(a.id, "transcribing")?.state == "transcribing")
        check(index.updateTranscript(a.id, "transcribing") == null)
        val incomplete = index.begin(500)
        incomplete.file.writeBytes(ByteArray(20))
        val recovered = RecordingIndex(root)
        recovered.recover()
        check(!incomplete.file.exists())
        check(recovered.read(b.id)?.source == "call" && recovered.read(b.id)?.route == "mic+playback")
        check(recovered.read(a.id)?.state == "failed")
        check(recovered.updateTranscript(b.id, "transcribed", "test only") == null)
        check(recovered.updateTranscript(b.id, "transcribing") != null)
        check(recovered.updateTranscript(b.id, "transcribed", "test only")?.transcript == "test only")
        check(RecordingIndex(root).read(b.id)?.transcript == "test only")
        check(runCatching { recovered.read("../private") }.isFailure)
        val bytes = root.listFiles()!!.filter { it.name.startsWith(b.id) }.sumOf { it.length() }
        check(recovered.rotate(bytes))
        check(recovered.list().single().id == b.id)
        check(recovered.delete(b.id))
        check(recovered.list().isEmpty())
        val log = RecordingEvents(root, 256, 3)
        log.append("started")
        val cursor=log.page(0,1).getLong("next")
        log.append("gap","reason" to "ANDROID_SILENCED")
        log.append("recovered")
        val page=log.page(cursor,1)
        check(page.getBoolean("more") && page.getJSONArray("events").getJSONObject(0).getString("type")=="gap")
        check(log.page(page.getLong("next"),1).getJSONArray("events").getJSONObject(0).getString("type")=="recovered")
        repeat(100) { log.append("level","peak" to it) }
        check(root.listFiles()!!.count { it.extension=="ndjson" }<=3 && root.listFiles()!!.sumOf { it.length() }<=768)
        val rotated=log.page(0,100)
        check(rotated.getBoolean("truncated") && rotated.getLong("latest")==103L)
        val tail=root.listFiles()!!.maxBy { it.name.substringAfter('-').substringBefore('.').toLong() }
        tail.appendText("{broken")
        val again=RecordingEvents(root,256,3)
        check(again.snapshot().last().getString("reason")=="PROCESS_LOST")
        check(again.page(103,1).getLong("next")==104L)
        check(runCatching { again.page(-1,1) }.isFailure)
        check(runCatching { again.page(0,101) }.isFailure)
        println("RecordingIndexTest passed including event rotation, cursor and crash recovery")
    } finally { root.deleteRecursively() }
}
