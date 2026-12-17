// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BtPeerAuthTest {

    @Test
    fun pendingPeerDoesNotCountUntilHelloAccepted() {
        val auth = PendingPeerAuth(challengeNonce = 42L, deadlineMs = 10_000)
        assertFalse(auth.countsAsPeer())
        assertTrue(auth.acceptHello("peer-1", "self", helloNonce = 42L, nowMs = 1_000))
        assertTrue(auth.countsAsPeer())
        assertEquals("peer-1", auth.authenticatedSenderId)
        // Exactly once: a second hello cannot re-authenticate the socket.
        assertFalse(auth.acceptHello("peer-2", "self", helloNonce = 42L, nowMs = 1_100))
        assertEquals("peer-1", auth.authenticatedSenderId)
    }

    @Test
    fun reflectedOwnHelloIsRejected() {
        val auth = PendingPeerAuth(challengeNonce = 7L, deadlineMs = 10_000)
        assertFalse(auth.acceptHello("self", "self", helloNonce = 7L, nowMs = 100))
        assertFalse(auth.countsAsPeer())
    }

    @Test
    fun helloForAnotherSocketsChallengeIsRejected() {
        // Captured hello replayed onto a different socket: nonce mismatch.
        val auth = PendingPeerAuth(challengeNonce = 111L, deadlineMs = 10_000)
        assertFalse(auth.acceptHello("peer-1", "self", helloNonce = 222L, nowMs = 100))
        assertFalse(auth.countsAsPeer())
    }

    @Test
    fun pendingSocketExpiresAndLateHelloDoesNotReviveIt() {
        val auth = PendingPeerAuth(challengeNonce = 1L, deadlineMs = 10_000)
        assertFalse(auth.isExpired(nowMs = 10_000))
        assertTrue(auth.isExpired(nowMs = 10_001))
        assertTrue(auth.expire(nowMs = 10_001))
        assertFalse(auth.acceptHello("peer-1", "self", helloNonce = 1L, nowMs = 10_002))
        assertFalse(auth.countsAsPeer())
    }

    @Test
    fun authenticatedPeerIsNeverDisplacedByNewSocket() {
        assertEquals(
            BtPeerAdmission.Decision.REJECT_AUTHENTICATED_EXISTS,
            BtPeerAdmission.decide(
                hasAuthenticatedPeer = true, hasPendingPeer = false,
                pendingCount = 0, maxPending = 8,
            ),
        )
    }

    @Test
    fun duplicatePendingAndPendingFloodAreRejected() {
        assertEquals(
            BtPeerAdmission.Decision.REJECT_PENDING_EXISTS,
            BtPeerAdmission.decide(false, hasPendingPeer = true, pendingCount = 1, maxPending = 8),
        )
        assertEquals(
            BtPeerAdmission.Decision.REJECT_TOO_MANY_PENDING,
            BtPeerAdmission.decide(false, hasPendingPeer = false, pendingCount = 8, maxPending = 8),
        )
        assertEquals(
            BtPeerAdmission.Decision.ADMIT_PENDING,
            BtPeerAdmission.decide(false, hasPendingPeer = false, pendingCount = 0, maxPending = 8),
        )
    }

    @Test
    fun legacyOpcodesAreDropped() {
        for (opcode in 0x00..0x0F) assertFalse(LegacyControlPolicy.accept(opcode))
        assertTrue(LegacyControlPolicy.accept(0x10))
        assertTrue(LegacyControlPolicy.accept(0x18))
    }
}
