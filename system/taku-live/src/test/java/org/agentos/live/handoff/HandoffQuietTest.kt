package org.agentos.live.handoff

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
    private val standby = host.copy(role = "standby", ownerId = pixel.id)
    private val listening = LiveFacts(live = true)

    private fun code(state: HandoffState, facts: LiveFacts = LiveFacts()) = state.quiet(facts).code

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
        assertEquals("MESH_INCOMPLETE", code(host.copy(meshReady = false), listening))
    }

    @Test fun aPhoneThatIsNotInControlSaysWhoIs() {
        val idle = standby.quiet(LiveFacts())
        assertEquals("STANDBY_NOT_JOINED", idle.code)
        assertTrue(idle.detail, idle.detail.startsWith("Pixel 1A2B 正在控制"))
        val waiting = standby.quiet(LiveFacts(live = true, waiting = true))
        assertEquals("NOT_HOST", waiting.code)
        assertEquals("Pixel 1A2B 正在控制，本机不收音。", waiting.detail)
        assertEquals("RELAYING", code(standby.copy(ownerId = "mac"), LiveFacts(live = true, waiting = true, relaying = true)))
        assertTrue(standby.copy(ownerId = "mac").quiet(LiveFacts()).detail.startsWith("Mac 正在控制"))
    }

    @Test fun groupTroubleComesBeforeLocalTrouble() {
        val locked = listening.copy(screenUsable = false)
        assertEquals("UNCERTAIN", code(host.copy(error = "uncertain"), locked))
        assertEquals("MESH_INCOMPLETE", code(host.copy(connected = false, role = "waiting", error = "disconnected"), locked))
        val paused = host.copy(role = "paused", ownerId = "", error = "disconnected").quiet(locked)
        assertEquals("PAUSED", paused.code)
        assertTrue(paused.detail, paused.detail.contains("有设备断开了连接"))
        assertEquals("TRANSFERRING", code(host.copy(role = "transferring"), listening))
    }

    @Test fun aRefusalIsExplainedInTheWordsOfItsCause() {
        val denied = host.copy(error = "denied", refusal = "not_in_standby")
        assertTrue(denied.errorText()!!.contains("没有加入 Live 待命"))
        assertTrue(host.copy(error = "denied", refusal = "window_protected").errorText()!!.contains("锁屏"))
        assertEquals(handoffError("denied"), host.copy(error = "denied", refusal = "from_a_newer_build").errorText())
        assertEquals(handoffError("timeout"), host.copy(error = "timeout", refusal = "not_in_standby").errorText())
        assertNull(host.errorText())
    }

    @Test fun anUnfinishedSessionIsFiledByWhatHappenedToIt() {
        fun file(stopped: String = "", standby: Boolean = false, handedOff: Int = 0, joined: Boolean = false, ran: Boolean = true, banner: String? = null) =
            unfinishedOutcome(stopped, standby, handedOff, joined, ran, banner, "Pixel 9 · 1A2B")
        assertEquals("STANDBY", file(standby = true, joined = true, ran = false).first)
        assertEquals("HANDED_OFF", file(standby = true, handedOff = 1).first)
        assertEquals("STOPPED_BY_PEER", file(stopped = "disconnected", standby = true, handedOff = 1).first)
        assertEquals("STOPPED_BY_PEER", file(stopped = "stop").first)
        assertEquals("NOT_STARTED" to "请先解锁手机。", file(ran = false, banner = "请先解锁手机。"))
        assertEquals("NOT_STARTED", file(ran = false).first)
        assertEquals("CANCELLED", file().first)
        for (case in listOf(file(standby = true, joined = true, ran = false), file(standby = true, handedOff = 1),
            file(stopped = "disconnected", standby = true), file(stopped = "stop"), file(ran = false), file())) {
            assertTrue(case.toString(), case.second.isNotBlank())
        }
        assertTrue(file(standby = true, handedOff = 1).second.contains("Pixel 9 · 1A2B"))
        assertTrue(file(stopped = "disconnected", standby = true).second.contains("连接中断"))
        assertTrue(file(stopped = "stop", standby = true).second.contains("被另一台设备停止"))
    }
}
