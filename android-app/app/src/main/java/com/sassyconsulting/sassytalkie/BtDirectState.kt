// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * Whether unpaired Bluetooth direct audio (BLE L2CAP CoC, API 29+) can work,
 * for user-facing explanation only. This never changes dial/relay behavior:
 * on Android 7-9 (API 24-28) or with an unsupported peer, pre-bonded RFCOMM
 * and the IP relay remain the paths, and the UI should say so instead of
 * silently never connecting (eval 2026-12-17 section 2 item 8).
 */
enum class BtDirectState {
    /** L2CAP direct audio is available (or no evidence otherwise). */
    SUPPORTED,

    /** This phone is below API 29: no L2CAP CoC, unpaired BT audio cannot form. */
    LOCAL_ANDROID_TOO_OLD,

    /** Peer published psm=0 / no offer, but may just be slow to listen. */
    PEER_PENDING,

    /** Peer still unsupported after the grace period: explain + steer to relay/pre-pairing. */
    PEER_UNSUPPORTED,
}

object BtDirectSupport {
    /** L2CAP connection-oriented channels landed in Android 10. */
    const val MIN_SDK_FOR_L2CAP = 29

    /** psm=0 is what a peer publishes before its listener is up; do not flash
     *  the unsupported warning on first sight. */
    const val PEER_GRACE_MS = 15_000L

    fun evaluate(
        sdkInt: Int,
        peerPsm: Int? = null,
        peerUnsupportedSinceMs: Long? = null,
        nowMs: Long = 0L,
        graceMs: Long = PEER_GRACE_MS,
    ): BtDirectState {
        if (sdkInt < MIN_SDK_FOR_L2CAP) return BtDirectState.LOCAL_ANDROID_TOO_OLD
        if (peerPsm != null && peerPsm > 0) return BtDirectState.SUPPORTED
        val since = peerUnsupportedSinceMs ?: return BtDirectState.SUPPORTED
        return if (nowMs - since >= graceMs) {
            BtDirectState.PEER_UNSUPPORTED
        } else {
            BtDirectState.PEER_PENDING
        }
    }

    /** True when the UI should show the explanation notice. */
    fun shouldExplain(state: BtDirectState): Boolean =
        state == BtDirectState.LOCAL_ANDROID_TOO_OLD ||
            state == BtDirectState.PEER_UNSUPPORTED
}
