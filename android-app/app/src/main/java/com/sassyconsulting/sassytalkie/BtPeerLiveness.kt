// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * Dead-peer liveness for one Bluetooth socket peer (pure logic,
 * JVM-testable).
 *
 * The only evidence that a peer is alive is bytes arriving from it: an
 * audio frame, a probe/echo, or its channel-sync keepalive. A successful
 * local write proves nothing — on a half-open link the kernel happily
 * buffers small keepalives for a peer that is gone, which is exactly how
 * the old detector defeated itself: it sent a keepalive every 3 s, stamped
 * "activity" on the write, then checked for 10 s of inactivity that could
 * therefore never occur. PTT transmitted into the void and canTransmit
 * stayed satisfied.
 *
 * So: [noteRx] is the only way to move the deadline. [noteLocalWrite]
 * exists to make the non-effect explicit and testable at call sites that
 * used to stamp activity — it deliberately does nothing.
 *
 * The clock starts at construction (socket connect): a peer that never
 * sends anything — not even its connect-time channel-sync — is declared
 * dead one timeout after connecting, instead of being counted forever.
 */
class BtPeerLiveness(connectedAtMs: Long) {

    @Volatile
    var lastRxMs: Long = connectedAtMs
        private set

    /** A full frame arrived from the peer. The only liveness evidence. */
    fun noteRx(nowMs: Long) {
        lastRxMs = nowMs
    }

    /**
     * A local write succeeded. NOT evidence the peer exists: deliberately
     * does not extend the deadline.
     */
    fun noteLocalWrite(@Suppress("UNUSED_PARAMETER") nowMs: Long) {
        // Intentionally empty. See class doc.
    }

    /** True when no frame has arrived for longer than [timeoutMs]. */
    fun isDead(nowMs: Long, timeoutMs: Long): Boolean =
        nowMs - lastRxMs > timeoutMs
}
