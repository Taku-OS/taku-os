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
    fun sharing() = apply { screen.choose(true); screen.connected(true) }
    fun sends(picture: ScreenPicture): Boolean { var sent = false; screen.send(picture) { sent = true }; return sent }
}

private fun picture(value: Int = 90) = ScreenPicture(16, 32, ByteArray(16 * 32 * 4) { value.toByte() }, 0)

private fun onlyATimeThatCanBeRightCounts() {
    val ms = 1_000_000L
    check(ScreenPicture.takenAt(4_000 * ms, 5_000 * ms, 90_000) == 89_000L) { "a second ago, whatever each clock says" }
    check(ScreenPicture.takenAt(4_999 * ms + 1, 5_000 * ms, 90_000) == 89_999L) { "never newer than it is" }
    for(stamp in listOf(0L, -1L, 5_000 * ms + 1)) check(ScreenPicture.takenAt(stamp, 5_000 * ms, 90_000) == 0L) { "$stamp" }
}

private fun nothingFromBeforeALockIsLeft() {
    val share = Share().sharing()
    val first = share.mirrors.single().apply { newest = picture() }
    val shown = share.screen.picture()!!
    check(share.sends(shown) && share.screen.grant == 1L)
    share.blocked = "DEVICE_LOCKED"
    check(!share.sends(shown) && first.closed && share.screen.shared) { "withheld at once, though the user still shares" }
    check(share.screen.picture() == null && share.mirrors.size == 1) { "nothing is captured meanwhile" }
    share.blocked = null
    check(share.screen.picture() == null && share.mirrors.size == 2) { "the old picture does not come back" }
    check(!share.sends(shown) && share.screen.grant == 2L) { "nor is it accepted from whoever kept it" }
    share.mirrors.last().newest = picture()
    check(share.sends(share.screen.picture()!!))
    share.screen.stop(); check(share.mirrors.all { it.closed } && !share.screen.shared)
}

private fun aLockDuringTheCaptureCounts() {
    val share = Share().sharing()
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
    val share = Share().sharing()
    val mirror = share.mirrors.single().apply { newest = picture() }
    val shown = share.screen.picture()!!
    mirror.newest = picture(0)
    check(share.screen.picture() == null && share.events.last().reason == "FLAG_SECURE" && !share.sends(shown)) { "what was shown before is void too" }
    check(!share.screen.visible() && !mirror.closed) { "only the next picture tells that it is over" }
    mirror.newest = picture()
    check(share.screen.picture() === mirror.newest && share.screen.grant == 2L)
}

private fun aSourceThatFailsEndsOnlyTheSharing() {
    val events = mutableListOf<LiveAudioEvent>()
    val screen = LiveScreenShare({ throw AudioFailure("PERMISSION_DENIED", "") }, { null }, { events += it })
    screen.choose(true); screen.connected(true)
    check(!screen.shared && events == listOf<LiveAudioEvent>(LiveAudioEvent.Video("none", false, reason = "PERMISSION_DENIED"))) { "$events" }
}

private fun theChoiceHoldsAtOnce() {
    val share = Share().sharing()
    share.mirrors.single().newest = picture()
    var shown = share.screen.picture()!!
    share.onAsk = { share.onAsk = {}; share.screen.choose(false) }
    check(!share.sends(shown) && !share.screen.shared) { "withdrawn while the last question was being answered" }
    check(!share.screen.visible() && share.mirrors.single().closed && share.screen.grant == 0L && share.events.last() == LiveAudioEvent.Video("none", false))

    // Off and on again before anybody looked: what was allowed before is void all the same.
    share.screen.choose(true); share.screen.visible(); share.mirrors.last().newest = picture(); shown = share.screen.picture()!!
    val grant = share.screen.grant
    share.screen.choose(false); share.screen.choose(true)
    check(!share.sends(shown) && share.screen.grant == grant + 1 && share.mirrors.size == 3 && share.mirrors[1].closed) { "a new permission with a new source" }
}

private fun nothingIsCapturedWithoutAConnection() {
    val share = Share(); share.screen.choose(true)
    check(!share.screen.visible() && share.screen.picture() == null && share.mirrors.isEmpty() && share.events.isEmpty())
    share.screen.connected(true)
    share.mirrors.single().newest = picture(); val shown = share.screen.picture()!!
    share.screen.connected(false)
    check(share.mirrors.single().closed && share.events.last().let { it.masked && it.reason == "RECONNECTING" } && !share.sends(shown) && share.screen.grant == 0L)
    share.screen.choose(false); share.screen.visible(); share.screen.connected(true)
    check(share.mirrors.size == 1 && share.events.last().source == "none") { "the newest choice counts, not the first" }
}

private fun theEndLetsGoOfTheCaptureInAnyCase() {
    val share = Share().sharing()
    val told = share.events.size
    // Hung up before anybody noticed that the user had turned the sharing off.
    share.screen.choose(false); share.screen.stop()
    check(share.mirrors.single().closed && share.screen.grant == 0L && share.events.size == told) { "let go, though there is no sharing to end: ${share.events}" }
    share.screen.stop(); check(!share.screen.visible() && share.mirrors.size == 1 && share.events.last() == LiveAudioEvent.Video("none", false)) { "the user's choice is still told, once" }
}

private fun aPermissionHoldsUntilAnythingChanges() {
    val share = Share().sharing(); val grant = share.screen.grant
    check(share.screen.holds(grant) && !share.screen.holds(grant + 1) && !share.screen.holds(0))
    share.screen.choose(false); check(!share.screen.holds(grant)) { "before the worker looks again" }
    share.screen.choose(true); check(!share.screen.holds(grant)) { "sharing again is another permission" }
    share.screen.visible(); check(share.screen.holds(grant + 1) && !share.screen.holds(grant))
    share.blocked = "DEVICE_LOCKED"; share.screen.visible(); check(!share.screen.holds(grant + 1) && !share.screen.holds(0))
}

fun main() {
    runTests(::theEndLetsGoOfTheCaptureInAnyCase, ::aPermissionHoldsUntilAnythingChanges, ::theChoiceHoldsAtOnce, ::nothingIsCapturedWithoutAConnection, ::nothingFromBeforeALockIsLeft, ::aLockDuringTheCaptureCounts, ::protectedWindowsAreFoundInThePicture, ::aSourceThatFailsEndsOnlyTheSharing, ::onlyATimeThatCanBeRightCounts)
    println("PASS LiveScreenShareTest: one permission per capture, nothing kept across a lock, checked before and after capture and before sending, the user's choice at once, nothing without a connection, always let go at the end, the real age of a picture or none")
}
