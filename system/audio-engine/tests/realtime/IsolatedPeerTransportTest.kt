// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import java.nio.ByteBuffer

private val SPEC = PeerSpec(PeerSpec.AudioSpec(), channel = PeerSpec.ChannelSpec("", negotiatedId = 0))

private class FakeWorker(val back: PeerWorkerEvents) : PeerWorker {
    val calls = mutableListOf<String>()
    val frames = mutableListOf<FrameHandle>()
    override fun prepare(spec: PeerSpec, media: SharedMedia) { calls += "prepare" }
    override fun createOffer(deadlineMs: Long) { calls += "offer" }
    override fun setAnswer(sdp: String) { calls += "answer:$sdp" }
    override fun send(message: DataFrame) { calls += "send:${message.bytes.size}" }
    override fun publish(frame: FrameHandle) { frames += frame }
    override fun sampleStats() { calls += "stats" }
    override fun release() { calls += "release" }
    override fun kill() { calls += "kill" }
}

private class Heard : PeerEvents {
    val events = mutableListOf<String>()
    override fun onFrameClock(apartMs: Long) { events += "clock:$apartMs" }
    override fun onLocalOffer(sdp: String) { events += "offer:$sdp" }
    override fun onIceState(state: IceState) { events += state.name }
    override fun onChannelOpen() { events += "open" }
    override fun onData(message: DataFrame) { events += "data:${message.text}" }
    override fun onStats(stats: PeerStats) { events += "stats" }
    override fun onAudioStarved(starvedMs: Long) { events += "starved:$starvedMs" }
    override fun onClosed(reason: CloseReason, detail: String?) { events += "closed:$reason" }
}

private class Rig {
    val media = SharedMedia(ByteBuffer.allocateDirect(SharedMedia.bytes(16_000)), 16_000)
    val tasks = mutableListOf<Pair<Long, () -> Unit>>()
    val heard = Heard()
    lateinit var worker: FakeWorker
    val transport = IsolatedPeerTransport(media, { FakeWorker(it).also { made -> worker = made } }, { delay, task -> tasks += delay to task })
    fun run(withinMs: Long = 0) { val due = tasks.filter { it.first <= withinMs }; tasks.removeAll(due); due.forEach { it.second() } }
    fun connected() = apply {
        transport.prepare(SPEC, heard); transport.createOffer(5_000); worker.back.onLocalOffer("o"); transport.setAnswer("a"); worker.back.onChannelOpen()
    }
}

private val released = mutableListOf<Long>()
private fun frame(id: Long, epoch: Long) = FrameHandle(id, epoch, 2, 2, 0, 0L, "pixels") { released += it }

private fun aPeerIsNegotiatedOnce() {
    val rig = Rig().connected()
    rig.worker.back.onLocalOffer("late")
    check(rig.worker.calls == listOf("prepare", "offer", "answer:a")) { "${rig.worker.calls}" }
    check(rig.heard.events == listOf("offer:o", "open"))
    check(runCatching { rig.transport.prepare(SPEC, rig.heard) }.isFailure)
}

private fun workerDeathEndsTheSessionOnceAndReleasesEverything() {
    released.clear()
    val rig = Rig().connected()
    rig.transport.audio.setActive(true); rig.transport.audio.write(ByteArray(3200), 3200)
    check(rig.transport.video.permit() == 1L)
    check(rig.transport.video.publish(frame(7, 1)) == SendResult.ACCEPTED)
    // Both the death recipient and the service connection report the same death.
    rig.worker.back.onFailed(CloseReason.WORKER_DIED, null)
    rig.worker.back.onFailed(CloseReason.WORKER_DIED, null)
    rig.transport.close(CloseReason.REQUESTED)
    rig.run()
    check(rig.heard.events.count { it.startsWith("closed") } == 1 && rig.heard.events.last() == "closed:WORKER_DIED") { "${rig.heard.events}" }
    check(rig.worker.calls.count { it == "release" } == 1)
    check(released == listOf(7L)) { "the frame the process held comes back" }
    check(rig.media.fill(ByteBuffer.allocateDirect(320)) == ExternalAudioFeed.Fill.INACTIVE)
    check(rig.transport.send(DataFrame.text("x")) == SendResult.NOT_OPEN)
    check(rig.transport.video.publish(frame(8, 1)) == SendResult.STALE && released == listOf(7L, 8L))
    rig.worker.back.onData(DataFrame.text("late")); rig.worker.back.onIceState(IceState.CONNECTED); rig.worker.back.onChannelOpen()
    check(rig.heard.events.last() == "closed:WORKER_DIED" && rig.transport.send(DataFrame.text("x")) == SendResult.NOT_OPEN)
}

private fun aStuckWorkerIsKilledAfterItsOwnDeadline() {
    val rig = Rig()
    rig.transport.prepare(SPEC, rig.heard); rig.transport.createOffer(5_000)
    rig.run(5_999); check("kill" !in rig.worker.calls)
    rig.run(6_000); rig.run()
    check(rig.worker.calls.takeLast(2) == listOf("kill", "release") && rig.heard.events == listOf("closed:OFFER_TIMEOUT"))
    val answered = Rig().connected()
    answered.run(6_000); check("kill" !in answered.worker.calls)
}

private fun aCallHungUpDuringItsSetupStartsNothing() {
    val rig = Rig()
    rig.transport.close(CloseReason.REQUESTED)
    rig.transport.prepare(SPEC, rig.heard); rig.transport.createOffer(5_000); rig.transport.setAnswer("a")
    rig.run(10_000)
    check(rig.worker.calls == listOf("release") && rig.heard.events == listOf("closed:REQUESTED")) { "${rig.worker.calls} ${rig.heard.events}" }
}

private fun channelMessagesAreBounded() {
    val rig = Rig().connected()
    val block = DataFrame(ByteArray(DataFrame.MAX_BYTES), binary = true)
    check(rig.transport.send(DataFrame(ByteArray(DataFrame.MAX_BYTES + 1), true)) == SendResult.TOO_LARGE)
    repeat(4) { check(rig.transport.send(block) == SendResult.ACCEPTED) }
    check(rig.transport.send(DataFrame.text("x")) == SendResult.BACKPRESSURE)
    rig.worker.back.onDataSent(DataFrame.MAX_BYTES)
    check(rig.transport.send(DataFrame.text("x")) == SendResult.ACCEPTED)
}

private fun framesNeedTheCurrentPermission() {
    released.clear()
    val rig = Rig().connected()
    val video = rig.transport.video
    check(video.publish(frame(1, 1)) == SendResult.STALE) { "nothing is permitted at first" }
    check(video.permit() == 1L)
    check(video.publish(frame(2, 1)) == SendResult.ACCEPTED)
    check(video.publish(frame(3, 1)) == SendResult.BACKPRESSURE)
    rig.worker.back.onFrameReleased(2)
    video.revoke()
    check(rig.media.videoEpoch == FrameGate.NONE) { "the worker sees the withdrawal without a message" }
    check(video.publish(frame(4, 1)) == SendResult.STALE)
    check(video.permit() == 2L) { "a withdrawn epoch cannot return" }
    check(video.publish(frame(5, 2)) == SendResult.ACCEPTED)
    check(released == listOf(1L, 3L, 2L, 4L)) { "$released" }
    rig.transport.close(CloseReason.CONNECTION_LOST)
    check(video.permit() == 3L)
    check(video.publish(frame(6, 3)) == SendResult.STALE && rig.media.videoEpoch == FrameGate.NONE) { "nothing is permitted once the peer has ended, and asking is no mistake" }
}

private fun aWithdrawnFrameNeverFollowsANewPermission() {
    released.clear()
    val rig = Rig().connected()
    val video = rig.transport.video
    video.permit(); check(video.publish(frame(1, 1)) == SendResult.ACCEPTED)
    // On its way to the worker, which compares its epoch with the shared one right before encoding.
    video.revoke(); video.permit()
    check(rig.media.videoEpoch == 2L && rig.worker.frames.single().epoch == 1L) { "the new permission is not for the old frame" }
    check(video.publish(frame(2, 1)) == SendResult.STALE && video.publish(frame(3, 2)) == SendResult.BACKPRESSURE)
    rig.worker.back.onFrameReleased(1)
    check(video.publish(frame(4, 2)) == SendResult.ACCEPTED)
}

private fun permissionsAndWithdrawalsMayMeet() {
    released.clear()
    val rig = Rig().connected(); val video = rig.transport.video
    val epochs = mutableListOf<Long>(); var failure: Throwable? = null
    val start = java.util.concurrent.CountDownLatch(1)
    val threads = listOf<() -> Unit>({ repeat(50_000) { epochs += video.permit() } }, { repeat(50_000) { video.revoke() } })
        .map { work -> Thread { start.await(); try { work() } catch(error: Throwable) { failure = error } }.apply { start() } }
    start.countDown(); threads.forEach { it.join(10_000); check(!it.isAlive) }
    check(failure == null) { "$failure" }
    check(epochs == (1L..50_000L).toList()) { "every permission has a number of its own" }
    video.revoke(); check(video.publish(frame(1, epochs.last())) == SendResult.STALE) { "whatever was permitted before is withdrawn" }
    check(video.publish(frame(2, video.permit())) == SendResult.ACCEPTED) { "and the next permission holds" }
}

private fun theClockIsReadOnceInAProcess() {
    var wall = 1_700_000_000_000L; var awakeMs = 5_000L
    val clock = FrameClock({ wall }, { awakeMs * 1_000_000 })
    val apart = clock.apartMs
    wall -= 2_790; awakeMs += 60_000
    check(apart == 1_699_999_995_000L && clock.apartMs == apart) { "a corrected wall clock is not read again" }
    check(FrameClock({ wall }, { awakeMs * 1_000_000 }).apartMs != apart) { "a new process reads it anew" }
    val rig = Rig()
    rig.transport.prepare(SPEC, rig.heard); rig.worker.back.onFrameClock(apart); rig.transport.createOffer(5_000); rig.worker.back.onLocalOffer("o")
    check(rig.heard.events == listOf("clock:$apart", "offer:o")) { "${rig.heard.events}" }
}

private fun theSpecSurvivesTheProcessBoundary() {
    val spec = PeerSpec(PeerSpec.AudioSpec(receive = true), PeerSpec.VideoSpec(listOf(PeerSpec.Codec("H264", mapOf("packetization-mode" to "1")), PeerSpec.Codec("VP8")), screen = false),
        PeerSpec.ChannelSpec("events", ordered = false), listOf(PeerSpec.IceServer(listOf("stun:host:1"), "u", "c")), 100)
    check(PeerSpec.fromJson(spec.toJson()) == spec && PeerSpec.fromJson(SPEC.toJson()) == SPEC)
}

fun main() {
    aPeerIsNegotiatedOnce()
    workerDeathEndsTheSessionOnceAndReleasesEverything()
    aStuckWorkerIsKilledAfterItsOwnDeadline()
    aCallHungUpDuringItsSetupStartsNothing()
    channelMessagesAreBounded()
    framesNeedTheCurrentPermission()
    aWithdrawnFrameNeverFollowsANewPermission()
    permissionsAndWithdrawalsMayMeet()
    theClockIsReadOnceInAProcess()
    theSpecSurvivesTheProcessBoundary()
    println("IsolatedPeerTransportTest: 10 passed")
}
