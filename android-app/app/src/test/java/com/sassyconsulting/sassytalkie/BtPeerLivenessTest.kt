// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BtPeerLivenessTest {

    @Test
    fun localWritesNeverExtendDeadline() {
        // The old bug: keepalive writes every 3 s kept a half-open peer
        // "active" forever against a 10 s timeout.
        val liveness = BtPeerLiveness(connectedAtMs = 0)
        for (t in 3_000L..60_000L step 3_000L) {
            liveness.noteLocalWrite(t)
        }
        assertTrue(liveness.isDead(nowMs = 10_001, timeoutMs = 10_000))
        assertTrue(liveness.isDead(nowMs = 60_000, timeoutMs = 10_000))
    }

    @Test
    fun rxFrameExtendsDeadline() {
        val liveness = BtPeerLiveness(connectedAtMs = 0)
        // Peer keepalive arrives at 9 s: deadline moves to 19 s.
        liveness.noteRx(nowMs = 9_000)
        assertFalse(liveness.isDead(nowMs = 19_000, timeoutMs = 10_000))
        assertTrue(liveness.isDead(nowMs = 19_001, timeoutMs = 10_000))
    }

    @Test
    fun silentPeerDiesOneTimeoutAfterConnect() {
        val liveness = BtPeerLiveness(connectedAtMs = 5_000)
        assertFalse(liveness.isDead(nowMs = 15_000, timeoutMs = 10_000))
        assertTrue(liveness.isDead(nowMs = 15_001, timeoutMs = 10_000))
    }

    @Test
    fun regularKeepaliveRxKeepsPeerAlive() {
        val liveness = BtPeerLiveness(connectedAtMs = 0)
        // Healthy idle link: peer channel-sync lands every 3 s.
        for (t in 0L..120_000L step 3_000L) {
            liveness.noteRx(t)
            assertFalse(liveness.isDead(nowMs = t + 2_999, timeoutMs = 10_000))
        }
    }
}
