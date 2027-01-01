package dev.wakemesh.runtime.lan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LinkStepTest {
    @Test
    fun `the service runs only with peers and the permission`() {
        assertEquals(LinkStep.START, linkStep(hasPeers = true, mayUseNetwork = true, hasCloud = false, isRunning = false))
        assertEquals(LinkStep.NOTHING, linkStep(hasPeers = true, mayUseNetwork = true, hasCloud = false, isRunning = true))
        assertEquals(LinkStep.STOP, linkStep(hasPeers = false, mayUseNetwork = true, hasCloud = false, isRunning = true))
        assertEquals(LinkStep.STOP, linkStep(hasPeers = true, mayUseNetwork = false, hasCloud = false, isRunning = true))
        assertEquals(LinkStep.NOTHING, linkStep(hasPeers = true, mayUseNetwork = false, hasCloud = false, isRunning = false))
        assertEquals(LinkStep.NOTHING, linkStep(hasPeers = false, mayUseNetwork = true, hasCloud = false, isRunning = false))
    }

    @Test
    fun `with the cloud the service runs without the local network`() {
        assertEquals(LinkStep.START, linkStep(hasPeers = true, mayUseNetwork = false, hasCloud = true, isRunning = false))
        assertEquals(LinkStep.STOP, linkStep(hasPeers = false, mayUseNetwork = false, hasCloud = true, isRunning = true))
    }
}
