package dev.wakemesh.runtime.lan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LinkStepTest {
    @Test
    fun `the service runs only with peers and the permission`() {
        assertEquals(LinkStep.START, linkStep(hasPeers = true, mayUseNetwork = true, isRunning = false))
        assertEquals(LinkStep.NOTHING, linkStep(hasPeers = true, mayUseNetwork = true, isRunning = true))
        assertEquals(LinkStep.STOP, linkStep(hasPeers = false, mayUseNetwork = true, isRunning = true))
        assertEquals(LinkStep.STOP, linkStep(hasPeers = true, mayUseNetwork = false, isRunning = true))
        assertEquals(LinkStep.NOTHING, linkStep(hasPeers = true, mayUseNetwork = false, isRunning = false))
        assertEquals(LinkStep.NOTHING, linkStep(hasPeers = false, mayUseNetwork = true, isRunning = false))
    }
}
