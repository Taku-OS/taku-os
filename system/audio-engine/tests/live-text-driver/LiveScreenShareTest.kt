// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** Keeps its newest picture, as the mirror does when nothing on the screen moves. */
private class Mirror : LiveScreenSource {
    var newest: ScreenPicture? = null
    var closed = false
    override fun latest(): ScreenPicture? { check(!closed) { "a closed mirror was read" }; return newest }
    override fun close() { closed = true; newest = null }
}

private class Share {
    var blocked: String? = null
    var onAsk: () -> Unit = {}
    val mirrors = mutableListOf<Mirror>()
    val events = mutableListOf<LiveAudioEvent.Video>()
    val screen = LiveScreenShare({ Mirror().also { mirrors += it } }, { onAsk(); blocked }, { events += it as LiveAudioEvent.Video })
}

private fun picture(value: Int = 90) = ScreenPicture(16, 32, ByteArray(16 * 32 * 4) { value.toByte() }, 0)

private fun nothingFromBeforeALockIsLeft() {
    val share = Share(); share.screen.set(true)
    val first = share.mirrors.single().apply { newest = picture() }
    val shown = share.screen.picture()!!
    check(share.screen.maySend(shown) && share.screen.grant == 1L)
    share.blocked = "DEVICE_LOCKED"
    check(!share.screen.maySend(shown) && first.closed && share.screen.shared) { "withheld at once, though the user still shares" }
    check(share.screen.picture() == null && share.mirrors.size == 1) { "nothing is captured meanwhile" }
    share.blocked = null
    check(share.screen.picture() == null && share.mirrors.size == 2) { "the old picture does not come back" }
    check(!share.screen.maySend(shown) && share.screen.grant == 2L) { "nor is it accepted from whoever kept it" }
    share.mirrors.last().newest = picture()
    check(share.screen.maySend(share.screen.picture()!!))
    share.screen.stop(); check(share.mirrors.all { it.closed } && !share.screen.shared)
}

private fun aLockDuringTheCaptureCounts() {
    val share = Share(); share.screen.set(true)
    share.mirrors.single().newest = picture()
    // The second question comes after the picture was taken.
    var asked = 0
    share.onAsk = { if(++asked == 2) share.blocked = "SENSITIVE_APP" }
    check(share.screen.picture() == null && share.events.last().reason == "SENSITIVE_APP")
    share.onAsk = {}
    // Locked and unlocked between two questions: a new permission all the same.
    share.blocked = null; share.screen.visible(); val grant = share.screen.grant
    share.blocked = "DEVICE_LOCKED"; share.screen.visible(); share.blocked = null; share.screen.visible()
    check(share.screen.grant == grant + 1)
}

private fun protectedWindowsAreFoundInThePicture() {
    val share = Share(); share.screen.set(true)
    val mirror = share.mirrors.single().apply { newest = picture() }
    val shown = share.screen.picture()!!
    mirror.newest = picture(0)
    check(share.screen.picture() == null && share.events.last().reason == "FLAG_SECURE" && !share.screen.maySend(shown)) { "what was shown before is void too" }
    check(!share.screen.visible() && !mirror.closed) { "only the next picture tells that it is over" }
    mirror.newest = picture()
    check(share.screen.picture() === mirror.newest && share.screen.grant == 2L)
}

private fun aSourceThatFailsEndsOnlyTheSharing() {
    val events = mutableListOf<LiveAudioEvent>()
    val screen = LiveScreenShare({ throw AudioFailure("PERMISSION_DENIED", "") }, { null }, { events += it })
    screen.set(true)
    check(!screen.shared && events == listOf<LiveAudioEvent>(LiveAudioEvent.Video("none", false, reason = "PERMISSION_DENIED"))) { "$events" }
}

fun main() {
    runTests(::nothingFromBeforeALockIsLeft, ::aLockDuringTheCaptureCounts, ::protectedWindowsAreFoundInThePicture, ::aSourceThatFailsEndsOnlyTheSharing)
    println("PASS LiveScreenShareTest: one permission per capture, nothing kept across a lock, checked before and after capture and before sending")
}
