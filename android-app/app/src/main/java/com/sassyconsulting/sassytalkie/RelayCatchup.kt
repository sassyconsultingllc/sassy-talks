// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-RLYCATCHUP4K
package com.sassyconsulting.sassytalkie

/**
 * Relay store-and-forward cursor. Mirrors `core::protocol::catchup_since_ms`
 * (desktop and iOS call that directly) so all three clients ask for the same
 * window.
 *
 * The relay retains ~30 s of room audio after a peer drops. A reconnecting
 * client sends `since=<ms>` and gets only frames that arrived after it went
 * dark, wrapped as OP_REPLAY_FRAME (unwrapped natively before decryption).
 * Frames already heard live are rejected by the AEAD replay window.
 */
object RelayCatchup {
    /** Gaps longer than this get no replay: a 20 s-late burst is a ghost transmission. */
    const val MAX_GAP_MS = 15_000L
    /** Covers the frame in flight when the socket died. */
    private const val MARGIN_MS = 250L

    /** The relay starts retaining audio when it sends the push; the talk starts just before. */
    private const val WAKE_MARGIN_MS = 1_000L
    /** A wake hint older than this (by our own clock) is for a call long over. */
    const val WAKE_HINT_TTL_MS = 45_000L

    /**
     * `since=` for the reconnect that answers a wake push. [wakeTsMs] is the
     * relay's clock at the moment it sent the push, so it lines up with the
     * relay's frame timestamps whatever this phone's clock says.
     *
     * A phone woken from a long sleep is past [MAX_GAP_MS] by definition, so
     * the gap rule gave it no replay and it missed the very transmission it
     * was woken for. That audio is not a ghost: it is the call.
     */
    fun sinceForWake(wakeTsMs: Long): Long? =
        if (wakeTsMs > 0L) (wakeTsMs - WAKE_MARGIN_MS).coerceAtLeast(0L) else null

    /** The cursor to send when both a wake hint and a gap cursor may exist: the earlier one. */
    fun choose(wakeSince: Long?, gapSince: Long?): Long? = when {
        wakeSince == null -> gapSince
        gapSince == null -> wakeSince
        else -> minOf(wakeSince, gapSince)
    }

    /** `since=` value for a reconnect, or null to skip catch-up. */
    fun sinceMs(lastAliveMs: Long, nowMs: Long): Long? {
        if (lastAliveMs <= 0L) return null
        if (nowMs - lastAliveMs > MAX_GAP_MS) return null
        return (lastAliveMs - MARGIN_MS).coerceAtLeast(0L)
    }
}
