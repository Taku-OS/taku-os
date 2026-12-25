// SPDX-License-Identifier: Apache-2.0
@file:Suppress("UNUSED_PARAMETER")
package org.agentos.assistant

import android.content.Context
import android.os.Messenger
import java.io.File
import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

object SongMicCaptureService {
    var active = true
    fun isActive() = active
}
object AudioCaptureService {
    var acquisitions = 0
    fun acquire(context: Context): AudioCaptureService { acquisitions++; return this }
    fun release(context: Context) = Unit
}
object AudioMeetingSummary {
    fun summarize(file: File, language: String, recordings: JSONArray): JSONObject = error("Unexpected summary")
}
object LiveGateway { const val AUDIO_SETTINGS = "" }
object SourceAdapters { fun readObject(file: File) = JSONObject(file.readText()) }

fun main(args: Array<String>) {
    val context = Context(File(args.single()))
    val bridge = AudioSessionBridge.get(context)
    val directory = File(context.filesDir, "audio-sessions").apply { mkdirs() }
    val scope = JSONObject().put("threadId", "thread").put("matterId", "thread/meeting")
    fun pausedMeeting(): JSONObject {
        val id = UUID.randomUUID().toString()
        val data = JSONObject(scope.toString()).put("resourceId", id).put("status", "paused")
            .put("params", JSONObject().put("purpose", "DICTATION")).put("recordAudio", false)
            .put("segments", JSONArray().put(JSONObject().put("text", "saved transcript")))
            .put("recordings", JSONArray().put(JSONObject().put("durationMs", 1234)))
        File(directory, "$id.json").writeText(data.toString())
        return JSONObject(scope.toString()).put("sessionId", id).put("operation", "resume")
    }
    val resume = pausedMeeting()
    val saved = File(directory, resume.getString("sessionId") + ".json")
    val original = saved.readText()
    val busy = runCatching { bridge.command(resume) }.exceptionOrNull()
    check(busy is IOException && busy.message == "RESOURCE_BUSY")
    val status = bridge.command(JSONObject(resume.toString()).put("operation", "status"))
    check(status.getString("status") == "paused" && !status.getBoolean("terminal"))
    check(saved.readText() == original && !bridge.microphoneBusy())
    check(AudioCaptureService.acquisitions == 0 && Messenger.calls == 0)

    // A new start and an engine-side RESOURCE_BUSY retain their original failure semantics.
    val start = bridge.command(JSONObject(scope.toString()).put("operation", "start"))
    check(start.getString("status") == "failed" && start.getString("error") == "RESOURCE_BUSY")
    check(runCatching { bridge.reserveVoiceMemo() }.exceptionOrNull()?.message == "RESOURCE_BUSY")
    SongMicCaptureService.active = false
    bridge.reserveVoiceMemo()
    check(bridge.microphoneBusy())
    check(runCatching { bridge.command(resume) }.exceptionOrNull()?.message == "RESOURCE_BUSY")
    check(saved.readText() == original && AudioCaptureService.acquisitions == 0)
    bridge.releaseVoiceMemo()
    check(!bridge.microphoneBusy())
    Messenger.busy = true
    val failed = bridge.command(pausedMeeting())
    check(failed.getString("status") == "failed" && failed.getString("error") == "RESOURCE_BUSY")
    check(!bridge.microphoneBusy())

    Messenger.busy = false
    val running = bridge.command(resume)
    check(running.getString("status") == "running" && bridge.microphoneBusy())
    check(running.getString("resourceId") == resume.getString("sessionId"))
    check(running.getString("text") == "saved transcript" && running.getLong("elapsedMs") == 1234L)
    check(runCatching { bridge.reserveVoiceMemo() }.exceptionOrNull()?.message == "RESOURCE_BUSY")
    println("Meeting resume after song microphone contention passed.")
}
