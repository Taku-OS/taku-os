package org.agentos.live.handoff

import org.agentos.agent.home.R
import org.junit.Assert.*
import org.junit.Test

class HandoffQuietTest {
    private val pixel = HandoffPeer("1a2b3412-0000-4000-8000-000000000000", "Pixel 9 · 1A2B")
    private val mac = HandoffPeer("mac", "MacBook")
    private val self = "c123aaaa-0000-4000-8000-000000000000"
    private val host = HandoffState(
        enabled = true, connected = true, meshReady = true, role = "host",
        selfName = "8300", selfId = self, ownerId = self, peers = listOf(mac, pixel),
    )
    private val standby = host.copy(role = "standby", ownerId = pixel.id, ownerMuted = false)
    private val listening = LiveFacts(live = true)

    private fun code(state: HandoffState, facts: LiveFacts = LiveFacts()) = state.quiet(facts).code

    @Test fun desktopRefusalsSuggestALocalNextStepWithoutEchoingRemoteText() {
        assertEquals(HandoffHint(R.string.live_handoff_share_disabled), refusalHint("share_disabled"))
        assertEquals(HandoffHint(R.string.live_handoff_read_only), refusalHint("read_only"))
        assertEquals(refusalHint("screen_locked"), refusalHint("mac_locked"))
        assertEquals(refusalHint("microphone_off"), refusalHint("no_microphone_permission"))
        assertEquals(refusalHint("no_account"), refusalHint("account_not_linked"))
        for (reason in listOf("no_screen_recording_permission", "app_open_failed", "dive_unavailable"))
            assertNotNull(refusalHint(reason))
        assertNull(refusalHint("untrusted message"))
    }

    @Test fun aloneItOnlyDependsOnTheSession() {
        assertEquals("OFF", code(HandoffState()))
        assertEquals("OK", code(HandoffState(), listening))
        assertEquals("LOCKED", code(HandoffState(), listening.copy(screenUsable = false)))
        assertEquals("PANEL_FOREGROUND", code(HandoffState(), listening.copy(panelInFront = true)))
        assertEquals("CONNECTING", code(HandoffState(), listening.copy(connecting = true)))
        assertEquals("MIC_MUTED", code(HandoffState(), listening.copy(micMuted = true)))
    }

    @Test fun theHostListensOnlyWithASession() {
        assertEquals("HOST_IDLE", code(host))
        assertEquals("OK", code(host, listening))
        assertEquals("MIC_MUTED", code(host, listening.copy(micMuted = true)))
        // A link still forming is not a reason to be deaf.
        assertEquals("OK", code(host.copy(meshReady = false), listening))
        // Alone again, with every link down, the holder keeps listening.
        assertEquals("OK", code(host.copy(connected = false, peers = emptyList()), listening))
    }

    @Test fun aPhoneThatIsNotInControlSaysWhoIs() {
        val idle = standby.quiet(LiveFacts())
        assertEquals("NOT_HOST", idle.code)
        assertTrue(idle.detail, idle.detail.contains("Pixel 1A2B 正在收音，本机不收音。"))
        val numbered = standby.copy(selfSlot = 1, peers = listOf(mac.copy(slot = 0), pixel.copy(slot = 2)))
        assertTrue(numbered.quiet(LiveFacts()).detail, numbered.quiet(LiveFacts()).detail.contains("2 号 · Pixel 1A2B 正在收音，本机不收音。"))
        assertEquals("HANDING_OFF", code(standby, LiveFacts(live = true, waiting = true)))
        assertTrue(standby.copy(ownerId = "mac").quiet(LiveFacts()).detail.contains("Mac 正在收音"))
    }

    @Test fun aRemoteMuteOrMissingSignalNeverInvitesSpeech() {
        for (body in listOf("", self, mac.id)) {
            val muted = standby.copy(bodyId = body, ownerMuted = true).quiet(LiveFacts())
            assertEquals(if (body == self) "BODY" else "NOT_HOST", muted.code)
            assertTrue(muted.detail, muted.detail.contains("已静音"))
            assertFalse(muted.detail, muted.detail.contains("正在收音"))
            val pending = standby.copy(bodyId = body, ownerMuted = null).quiet(LiveFacts())
            assertTrue(pending.detail, pending.detail.contains("待确认"))
        }
        assertEquals("CONFIRM_MIC", code(standby.copy(confirmationId = "once")))
        assertEquals("HANDING_OFF", code(standby.copy(listening = false)))
        assertEquals("MIC_MUTED", code(host.copy(ownerMuted = true), listening))
    }

    @Test fun takingOverAndALostHolderAreSaidPlainly() {
        assertEquals("TAKING_OVER", code(host.copy(takingOver = true), listening.copy(connecting = true)))
        assertEquals("LOCKED", code(host.copy(takingOver = true), LiveFacts(screenUsable = false)))
        val lost = standby.copy(role = "transferring", holderLost = true)
        assertEquals("HOLDER_LOST", code(lost))
        assertTrue(lost.quiet(LiveFacts()).detail.contains("失联"))
        assertEquals("TRANSFERRING", code(host.copy(role = "transferring"), listening))
    }

    @Test fun groupTroubleComesBeforeLocalTrouble() {
        val locked = listening.copy(screenUsable = false)
        val paused = host.copy(role = "paused", ownerId = "", error = "unready").quiet(locked)
        assertEquals("PAUSED", paused.code)
        assertTrue(paused.detail, paused.detail.contains("设备未能接手"))
        // Not paired yet, or between groups: only the session matters.
        assertEquals("LOCKED", code(host.copy(connected = false, role = "waiting", error = "disconnected"), locked))
    }

    @Test fun aRefusalIsExplainedInTheWordsOfItsCause() {
        fun reason(code: String) = host.copy(error = "denied", refusal = code).errorHints().single()
        assertEquals(HandoffHint(R.string.live_handoff_enable, true), reason("continuity_off"))
        assertEquals(HandoffHint(R.string.live_handoff_unlock, true), reason("screen_locked"))
        assertEquals(HandoffHint(R.string.live_handoff_sign_in, true), reason("no_account"))
        assertEquals(HandoffHint(R.string.live_handoff_declined), reason("from_a_newer_build"))
        val restored = HandoffHint(R.string.live_handoff_restored)
        val back = host.copy(error = "reverted", refusal = "microphone_off")
        assertEquals(listOf(restored, HandoffHint(R.string.live_handoff_mic_denied, true)), back.errorHints())
        assertEquals(listOf(restored), back.copy(refusal = "").errorHints())
        assertTrue(host.errorHints().isEmpty())
        assertTrue(back.copy(error = "cancelled").errorHints().isEmpty())
    }

    @Test fun anUnfinishedSessionIsFiledByWhatHappenedToIt() {
        fun file(stopped: String = "", waiting: Boolean = false, released: Boolean = false, took: Boolean = false, ran: Boolean = true, banner: String? = null) =
            unfinishedOutcome(stopped, waiting, released, took, ran, banner, "Pixel 9 · 1A2B")
        assertEquals("HANDED_OFF", file(released = true).first)
        assertEquals("REVERTED", file(stopped = "reverted", took = true, ran = false).first)
        assertEquals("REVERTED", file(stopped = "superseded").first)
        assertEquals("STOPPED_BY_PEER", file(stopped = "disconnected", waiting = true).first)
        assertEquals("STOPPED_BY_PEER", file(stopped = "stop").first)
        assertEquals("NOT_STARTED" to "请先解锁手机。", file(ran = false, banner = "请先解锁手机。"))
        assertEquals("NOT_STARTED", file(took = true, ran = false).first)
        assertEquals("NOT_STARTED", file(ran = false).first)
        assertEquals("CANCELLED", file().first)
        for (case in listOf(file(released = true), file(stopped = "reverted"), file(stopped = "disconnected", waiting = true),
            file(stopped = "stop"), file(took = true, ran = false), file(ran = false), file())) {
            assertTrue(case.toString(), case.second.isNotBlank())
        }
        assertTrue(file(released = true).second.contains("Pixel 9 · 1A2B"))
        assertTrue(file(stopped = "disconnected", waiting = true).second.contains("连接中断"))
        assertTrue(file(stopped = "stop").second.contains("被另一台设备停止"))
    }
}
