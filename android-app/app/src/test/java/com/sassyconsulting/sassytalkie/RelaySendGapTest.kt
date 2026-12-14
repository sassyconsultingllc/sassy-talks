// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelaySendGapTest {
    @Test
    fun `a socket that has never sent is not judged`() {
        assertFalse(RelaySendGap.reaped(lastSendElapsedMs = 0L, nowElapsedMs = 60_000L))
    }

    @Test
    fun `normal heartbeat spacing keeps the socket`() {
        assertFalse(RelaySendGap.reaped(1_000L, 3_000L))
        assertFalse(RelaySendGap.reaped(1_000L, 5_000L))
        // One missed keepalive is still inside the relay's 8 s window.
        assertFalse(RelaySendGap.reaped(1_000L, 9_000L))
    }

    @Test
    fun `a sleep longer than the reap window means the relay dropped us`() {
        assertTrue(RelaySendGap.reaped(1_000L, 11_000L))
        assertTrue(RelaySendGap.reaped(1_000L, 3_600_000L))
    }
}
