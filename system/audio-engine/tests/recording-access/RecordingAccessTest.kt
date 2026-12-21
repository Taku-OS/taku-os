// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONObject
import java.nio.file.Files

fun main() {
    val dir = Files.createTempDirectory("recording-access-test").toFile()
    try {
        val context = Context(dir)
        val secret = "test-private-transcript"
        val index = RecordingAccess.index(context)
        val pending = index.begin(10)
        pending.file.writeBytes(byteArrayOf(1, 2, 3))
        val segment = index.seal(pending, 20, 10)
        index.updateTranscript(segment.id, "transcribing")
        index.updateTranscript(segment.id, "transcribed", secret)
        val args = JSONObject().put("segmentId", segment.id)
        fun call(method: String, input: JSONObject = JSONObject(), trusted: Boolean = true) =
            RecordingAccess.execute(context, "recording/$method", input, trusted)
        fun denied(code: String, operation: () -> Unit) =
            check((runCatching(operation).exceptionOrNull() as? AudioFailure)?.code == code)
        for (method in listOf("transcript","visualiser","events","list", "read", "transcribe", "delete", "start", "resume", "configure")) {
            RecordingArchive.unlocked = false
            denied("UNLOCK_REQUIRED") { call(method, args) }
            RecordingArchive.unlocked = true
            denied("PERMISSION_DENIED") { call(method, args, false) }
        }
        check(index.read(segment.id)?.transcript == secret)
        check(RecordingArchive.transcriptions == 0 && context.activityStarts == 0)
        check(!call("list").toString().contains(secret))
        check(call("read", args).getString("transcript") == secret)
        RecordingArchive.calls = 0; RecordingArchive.lockOnSecondCheck = true
        denied("UNLOCK_REQUIRED") { call("read", args) }
        RecordingArchive.calls = 0
        denied("UNLOCK_REQUIRED") { call("list") }
        val window = JSONObject().put("from",0L).put("to",100L)
        RecordingArchive.calls = 0
        denied("UNLOCK_REQUIRED") { call("transcript",window) }
        RecordingArchive.lockOnSecondCheck = false
        check(index.settle(segment.id,0,10,secret))
        check(call("transcript",window).getJSONArray("utterances").getJSONObject(0).getString("text")==secret)
        for (input in listOf("{}", """{"sinceMinutes":0}""", """{"sinceMinutes":61}""",
            """{"from":0,"to":3600001}""","""{"sinceMinutes":5,"maxChars":12001}""",
            """{"sinceMinutes":5,"from":1}""","""{"sinceMinutes":"5"}""","""{"sinceMinutes":1,"show":1}"""))
            denied("INVALID_ARGUMENT") { call("transcript",JSONObject(input)) }
        RecordingArchive.unlocked = false
        check(!call("status").toString().contains(secret))
        call("pause"); check(RecordingCapture.command == "pause")
        call("stop"); check(RecordingCapture.command == "stop")
        RecordingArchive.unlocked = true
        check(call("start").getString("state") == "CONFIRM_ON_DEVICE")
        check(context.activityStarts == 1)
        check(!call("status").getBoolean("enabled")) // merely opening UI cannot start capture
        denied("INVALID_ARGUMENT") { call("read", JSONObject().put("segmentId", "../secret")) }
        denied("INVALID_ARGUMENT") { call("configure", JSONObject().put("segmentSeconds", "300")) }
        fun select(model: Any) = call("configure", JSONObject().put("asrModel", model))
        denied("INVALID_ARGUMENT") { select("unknown") }
        denied("INVALID_ARGUMENT") { select(true) }
        check(RecordingCapture.settings().asrModel == RecordingConfig.DEFAULT_ASR)
        select(RecordingConfig.LEGACY_ASR)
        RecordingCapture.enabled = true
        denied("RESOURCE_BUSY") { select(RecordingConfig.DEFAULT_ASR) }
        RecordingCapture.enabled = false
        call("configure",JSONObject().put("autoTranscribe",false))
        check(RecordingCapture.settings().asrModel == RecordingConfig.LEGACY_ASR)
        select(RecordingConfig.DEFAULT_ASR)
        check(!RecordingCapture.settings().autoTranscribe)
        call("configure",JSONObject().put("autoTranscribe",true))
        check(RecordingCapture.settings().autoTranscribe)
        RecordingAccess.events(context).append("started")
        check(call("events").getLong("next")==1L)
        denied("INVALID_ARGUMENT") { call("events",JSONObject().put("since",-1)) }
        check(!call("events").toString().contains(secret))
        call("transcribe", args); check(RecordingArchive.transcriptions == 1)
        call("transcribe", JSONObject(args.toString()).put("asrModel",RecordingConfig.DEFAULT_ASR))
        denied("INVALID_ARGUMENT") { call("transcribe",JSONObject(args.toString()).put("asrModel","unknown")) }
        call("configure",JSONObject().put("speechOnly",false))
        check(!RecordingCapture.settings().speechOnly)
        call("configure",JSONObject().put("speechOnly",true))
        call("delete", args)
        check(index.read(segment.id) == null)
        println("RecordingAccessTest passed: D3 on dispatch and response, third-party denial, explicit confirmation, metadata only list, local transcript and mutation")
    } finally { dir.deleteRecursively() }
}
