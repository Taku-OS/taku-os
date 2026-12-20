// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.net.LocalSocket
import android.util.Log
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject

fun main() {
    val reports = mutableListOf<Long>()
    val counter = ConfigDiagnostics { _, count -> reports.add(count) }
    for (now in listOf(0L,1L,29999L,30000L)) counter.failure("CONNECT_IO",now)
    check(reports == listOf(1L,4L))

    fun subscribe(frames: String, expected: String, uid: Int = 1000): Int {
        LocalSocket.frames = frames
        LocalSocket.uid = uid
        val result = LinkedBlockingQueue<String>()
        var received = 0
        EngineConfig({ received++ },{ result.offer(it) }).use { config ->
            config.start()
            check(result.poll(2,TimeUnit.SECONDS) == expected)
        }
        val socket = LocalSocket.latest!!
        if (uid == 1000) {
            check(socket.outputStream.toString() == "{\"op\":\"subscribe\"}\n")
            check(socket.soTimeout == if (received == 0) 5000 else 30000)
        } else check(socket.outputStream.size() == 0)
        return received
    }
    check(subscribe("","FIRST_FRAME_EOF") == 0)
    check(subscribe("","PEER_DENIED",12345) == 0)
    check(subscribe("private-test-value\n","PARSE_INVALID") == 0)
    check(subscribe("""{"enabled":"false","audioEnabled":true}""","SCHEMA_INVALID") == 0)
    check(subscribe("""{"enabled":true,"audioEnabled":false}""","STREAM_EOF") == 1)
    check(Log.warnings.single() == "channel=subscribe reason=FIRST_FRAME_EOF failures=1")
    LocalSocket.frames = "private-test-value"
    check(runCatching { EngineConfig.control(JSONObject()) }.isFailure)
    check(Log.warnings.last() == "channel=control reason=PARSE_INVALID failures=1")

    val dir = Files.createTempDirectory("recording-config").toFile()
    try {
        val log = RecordingEvents(dir)
        val gate = RecordingConfigGate()
        fun step(paused: Boolean=false) = RecordingState.select(paused,!gate.state.blocked,"ambient","mic")
        check(step().source == "ambient")
        gate.unavailable("FIRST_FRAME_EOF",0)
        gate.unavailable("CONNECT_IO",1500)
        check(step().source == "ambient")
        val status = gate.state.addTo(JSONObject())
        check(status.getString("configError") == "CONNECT_IO" && status.getLong("configFailures") == 2L)
        gate.unavailable("CONNECT_IO",30000)
        gate.snapshot(true,true)
        check(step().source == "ambient" && gate.state.error == null)
        gate.snapshot(true,false)
        check(step().reason == "POLICY_DISABLED")
        gate.unavailable("STREAM_EOF",60000)
        check(step().source == "gap" && step(true).source == "paused")
        gate.snapshot(false,true)
        check(gate.state.blocked)
        gate.snapshot(true,true)
        check(step(true).source == "paused" && step().source == "ambient")
        gate.drain(log)
        val events = log.snapshot()
        check(events.map { it.getString("type") } == listOf("configUnavailable","configUnavailable",
            "configRecovered","configDisabled","configUnavailable","configRecovered","configEnabled"))
        check(events[1].getLong("count")==3L && events[4].getBoolean("blocked"))
        check(!RecordingConfigGate().state.blocked)
    } finally { dir.deleteRecursively() }
    println("ConfigTest passed")
}
