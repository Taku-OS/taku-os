package org.agentos.live.handoff

import org.junit.Assert.assertEquals
import org.junit.Test

class HandoffLabelsTest {
    @Test fun idleLabelNamesTheFeatureBeforeFirstPairing() {
        assertEquals("多设备交接", HandoffState().statusText())
    }

    @Test fun roleRemainsLegibleForLongNames() {
        val remote = HandoffState(enabled = true, connected = true, role = "standby", peer = "A".repeat(48))
        assertEquals("Mac 控制", remote.statusText())
        assertEquals("本机控制", remote.copy(role = "host").statusText())
        assertEquals("正在交接", remote.copy(role = "transferring").statusText())
        assertEquals("已暂停", remote.copy(role = "paused").statusText())
    }
}
