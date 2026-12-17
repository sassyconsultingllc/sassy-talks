// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * Admission + authentication state for one Bluetooth socket peer (pure
 * logic, JVM-testable). The cryptography itself is not here: the transport
 * verifies a sealed hello through the existing AuthenticatedControlPlane
 * envelope and feeds the result in.
 *
 * A socket starts PENDING: it is not counted as a peer, does not satisfy
 * canTransmit, receives no TX audio, and its RX frames are not decoded,
 * echoed, or acted on. It becomes AUTHENTICATED only by answering this
 * socket's random challenge with a hello sealed under the room key
 * (challenge-bound, so a captured hello cannot be replayed onto another
 * socket, and our own hello reflected back at us is rejected by sender
 * id). Pending sockets expire: proving nothing within the deadline is a
 * disconnect, not a peer.
 */
object BtPeerAdmission {
    enum class Decision {
        ADMIT_PENDING,
        /** An authenticated peer already holds this address: never displaced. */
        REJECT_AUTHENTICATED_EXISTS,
        /** A pending socket already holds this address; first one wins. */
        REJECT_PENDING_EXISTS,
        /** Too many unauthenticated sockets already; bound the resource. */
        REJECT_TOO_MANY_PENDING,
    }

    fun decide(
        hasAuthenticatedPeer: Boolean,
        hasPendingPeer: Boolean,
        pendingCount: Int,
        maxPending: Int,
    ): Decision = when {
        hasAuthenticatedPeer -> Decision.REJECT_AUTHENTICATED_EXISTS
        hasPendingPeer -> Decision.REJECT_PENDING_EXISTS
        pendingCount >= maxPending -> Decision.REJECT_TOO_MANY_PENDING
        else -> Decision.ADMIT_PENDING
    }
}

class PendingPeerAuth(
    /** Random challenge this socket issued; the hello must bind it. */
    val challengeNonce: Long,
    private val deadlineMs: Long,
) {
    enum class State { PENDING, AUTHENTICATED, EXPIRED }

    @Volatile
    var state: State = State.PENDING
        private set

    /** Authenticated sender id once proven; null while pending/expired. */
    @Volatile
    var authenticatedSenderId: String? = null
        private set

    /** Only an authenticated peer may be counted / satisfy canTransmit. */
    fun countsAsPeer(): Boolean = state == State.AUTHENTICATED

    fun isExpired(nowMs: Long): Boolean =
        state == State.PENDING && nowMs > deadlineMs

    /**
     * Record a hello that the transport has already AEAD-opened under the
     * room key. Still rejected here if it is our own hello reflected back
     * (sender == self), if it answers a different socket's challenge
     * (replay), or if this socket already authenticated/expired.
     * Returns true exactly once, on the PENDING -> AUTHENTICATED edge.
     */
    @Synchronized
    fun acceptHello(senderId: String, selfSenderId: String, helloNonce: Long, nowMs: Long): Boolean {
        if (state != State.PENDING) return false
        if (nowMs > deadlineMs) {
            state = State.EXPIRED
            return false
        }
        if (senderId.isBlank() || senderId == selfSenderId) return false
        if (helloNonce != challengeNonce) return false
        authenticatedSenderId = senderId
        state = State.AUTHENTICATED
        return true
    }

    @Synchronized
    fun expire(nowMs: Long): Boolean {
        if (!isExpired(nowMs)) return false
        state = State.EXPIRED
        return true
    }
}

/**
 * Legacy single-byte control opcodes (< 0x10: PTT_START/STOP, READY_ACK,
 * PING, CHANNEL_SYNC) carry no authentication at all and cannot be sealed
 * into the authenticated envelope (the codec rejects inner opcodes
 * < 0x10). They are dropped, never acted on: an unauthenticated
 * PTT_START must not hold the floor. Upgraded peers already send sealed
 * PTT_START_V2 / PTT_STOP_V2, so dropping legacy loses no floor signal
 * between current builds; READY_ACK counting is the only casualty and
 * the press path already proceeds after its timeout without ACKs.
 */
object LegacyControlPolicy {
    fun accept(opcode: Int): Boolean = opcode >= 0x10
}
