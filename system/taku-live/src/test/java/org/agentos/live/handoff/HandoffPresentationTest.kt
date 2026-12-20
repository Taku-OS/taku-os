package org.agentos.live.handoff

import org.junit.Assert.*
import org.junit.Test

class HandoffPresentationTest {
    private val one = HandoffPeer("abcd1111", "Same model", 1, muted = true, singleSession = true)
    private val two = HandoffPeer("abcd2222", "Same model", 2, muted = false, singleSession = true)
    private val computer = HandoffPeer("mac", "Desktop", 3, muted = false)
    private val group = HandoffState(
        enabled = true, connected = true, role = "host", ownerId = "local", selfId = "local", selfSlot = 0,
        ownerMuted = false, canAnchor = true, singleSession = true, peers = listOf(computer, two, one),
    )

    @Test fun aFailedFirstPairingLeavesTheStandaloneStartVisible() {
        assertFalse(HandoffState().showsCard)
        assertFalse(HandoffState(enabled = true, role = "waiting", error = "disconnected").showsCard)
        assertFalse(group.copy(connected = false, peers = emptyList()).showsCard)
        assertTrue(group.showsCard)
        val paused = group.copy(role = "paused", ownerId = "", listening = false)
        assertTrue(paused.showsCard)
        assertEquals("", paused.operatedId)
        assertEquals(group.selfId, paused.returnRoute()?.target)
        assertTrue(paused.destinations().isEmpty())
        assertNull(handoffError("cancelled"))
        assertNotNull(refusalText("mic_changed"))
    }

    @Test fun numberedRowsDoNotDependOnConnectionOrderOrModelNames() {
        assertEquals(listOf(one.id, two.id, computer.id), group.destinations().map { it.target })
        assertEquals(1 to "", group.numberOrTag(one.id))
        assertEquals(2 to "", group.numberOrTag(two.id))
        assertEquals(0 to "", group.numberOrTag(group.selfId))
        assertNull(group.switchPeer(null))
        assertNull(group.switchPeer("not-linked"))
        assertEquals(two, group.switchPeer(two.id))
        for (slot in listOf(-1, 1)) {
            val joining = group.copy(peers = listOf(one.copy(slot = slot), two.copy(slot = slot)))
            val reversed = joining.copy(peers = joining.peers.reversed())
            assertNotEquals(joining.numberOrTag(one.id), joining.numberOrTag(two.id))
            assertEquals(joining.numberOrTag(one.id), reversed.numberOrTag(one.id))
            assertEquals(joining.numberOrTag(two.id), reversed.numberOrTag(two.id))
        }
    }

    @Test fun phoneSwitchCanKeepTheCurrentMicOrFollowTheNewPhone() {
        assertEquals(HandoffRoute(one.id, group.selfId, false), group.route(one.id))
        assertEquals(HandoffRoute(two.id, group.selfId, true), group.copy(ownerMuted = true).route(two.id))
        for (follow in listOf(group.copy(singleSession = false), group.copy(canAnchor = false),
            group.copy(peers = listOf(one.copy(singleSession = false))))) {
            assertEquals(HandoffRoute(one.id, one.id, true), follow.route(one.id))
        }
        assertEquals(HandoffRoute(computer.id, computer.id, false), group.route(computer.id))
        assertNull(group.copy(peers = listOf(computer.copy(muted = null))).route(computer.id).muted)
    }

    @Test fun localMicChecksFollowTheActualRouteAndDoNotLeakOutOfTheGroup() {
        assertTrue(HandoffState(selfMuted = true).claimNeedsMic)
        assertTrue(group.copy(role = "waiting", ownerId = "", selfMuted = true).claimNeedsMic)
        val paused = group.copy(role = "paused", ownerId = "")
        assertTrue(paused.claimNeedsMic)
        assertFalse(paused.copy(selfMuted = true).claimNeedsMic)
        val otherPhone = group.copy(role = "standby", ownerId = one.id, peers = listOf(one.copy(canAnchor = true)))
        assertFalse(otherPhone.claimNeedsMic)
        assertTrue(otherPhone.copy(singleSession = false).claimNeedsMic)
        assertFalse(otherPhone.copy(singleSession = false, selfMuted = true).claimNeedsMic)
        val desktop = group.copy(role = "standby", ownerId = computer.id)
        assertTrue(desktop.claimNeedsMic)
        assertFalse(desktop.copy(selfMuted = true).claimNeedsMic)
    }

    @Test fun onlyTheConfirmedScreenOwnsThePointerAcrossAllViews() {
        val holder = group.copy(bodyId = one.id)
        val origin = HandoffPeer(group.selfId, "Phone", 0, muted = false, singleSession = true, canAnchor = true)
        val operated = holder.copy(role = "standby", selfId = one.id, selfSlot = one.slot, selfMuted = true,
            peers = listOf(origin, two, computer))
        val idle = operated.copy(selfId = two.id, selfSlot = two.slot, peers = listOf(origin, one, computer))
        val all = listOf(holder, operated, idle)
        assertEquals(listOf(one.id), all.filter { it.localOperation }.map { it.selfId })
        assertTrue(all.all { it.operatedId == one.id && it.ownerId == origin.id })
        assertTrue(holder.destinations().isEmpty())
        assertEquals(HandoffRoute(origin.id, origin.id, false), holder.returnRoute())
        assertNull(operated.returnRoute())
        assertEquals(listOf(origin.id, two.id, computer.id), operated.destinations().map { it.target })
        assertEquals(HandoffRoute(two.id, origin.id, false), operated.route(two.id))
        assertEquals(two, operated.switchPeer(two.id))
        assertNull(operated.transferPeer(two.id)) // A remote screen does not inherit the holder's tool permissions.
        assertTrue(idle.destinations().isEmpty())
        assertEquals(HandoffRoute(two.id, origin.id, false), idle.returnRoute())
        assertNull(idle.switchPeer(one.id))
        assertFalse(operated.copy(listening = false).localOperation)
        assertFalse(operated.copy(holderLost = true).localOperation)
    }

    @Test fun delayedApprovalAndCancellationCannotChangeANewerDecision() {
        val first = group.copy(confirmationId = "first", confirmationTargetId = one.id, canCancel = true)
        val second = first.copy(confirmationId = "next")
        assertTrue(first.acceptsDecision("first", one.id))
        assertFalse(first.acceptsDecision("first", two.id))
        assertFalse(first.acceptsDecision("first", null))
        assertFalse(second.acceptsDecision("first", one.id))
        assertFalse(group.acceptsDecision("", ""))
        assertTrue(first.acceptsCancellation("first"))
        assertFalse(second.acceptsCancellation("first"))
        assertFalse(first.acceptsCancellation(null))
        assertFalse(group.acceptsCancellation(null))
        val transferring = group.copy(canCancel = true, pendingTargetId = two.id)
        assertTrue(transferring.acceptsCancellation(null))
        assertFalse(transferring.acceptsCancellation("first"))
    }

    @Test fun pendingDecisionsAndReclaimsDoNotOfferCompetingSwitchesOrDisableResume() {
        val standby = group.copy(role = "standby", ownerId = computer.id)
        val switching = standby.copy(role = "transferring", pendingTargetId = group.selfId, canCancel = true)
        val arriving = group.copy(takingOver = true, listening = false)
        val confirmation = group.copy(confirmationId = "decision", confirmationTargetId = two.id)
        assertEquals(HandoffRoute(group.selfId, group.selfId, false), standby.returnRoute())
        for (pending in listOf(switching, arriving, confirmation)) {
            assertTrue(pending.destinations().isEmpty())
            assertNull(pending.returnRoute())
            assertTrue(shouldShowResume(active = true, waiting = true, group = pending))
        }
        assertFalse(shouldShowResume(active = false, waiting = true, group = standby))
        assertTrue(shouldShowResume(active = true, waiting = false, group = arriving))
        assertFalse(shouldShowResume(active = false, waiting = false, group = confirmation))
    }
}
