// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * Retry policy for reading a peer's L2CAP offer over GATT.
 *
 * The offer used to be read exactly once per GATT connection: a read error,
 * a psm=0 ("listener not up yet" — exactly what a peer publishes in the
 * window before its L2CAP accept thread opens the channel), or a busy stack
 * marked the peer L2CAP-unsupported until BLE link loss and forced an
 * RFCOMM dial to a BLE random address, which cannot succeed unpaired.
 *
 * psm=0 and read errors are transient, so they retry with bounded backoff.
 * A missing characteristic is not transient — the peer's service table is
 * complete once discovered, so no characteristic means an older build and
 * the RFCOMM fallback should start immediately. After the bounded retries
 * are exhausted the caller falls back, but keeps a slow periodic re-read so
 * a listener that comes up late (or a PSM that changes on re-listen, on a
 * peer too old to notify) is still picked up without a BLE reconnect.
 */
internal object OfferRetryPolicy {

    enum class Outcome { DIALABLE, NOT_LISTENING_YET, READ_ERROR, NO_CHARACTERISTIC }

    /** Bounded fast retries before declaring the peer unavailable. */
    const val MAX_ATTEMPTS = 7
    /** Slow re-read cadence after fallback / after a successful read, so a
     *  changed PSM propagates even if the notify subscription failed. */
    const val PERIODIC_REREAD_MS = 45_000L

    /**
     * Delay before retry number [attempt] (1-based: the delay after the
     * first failed read), or null when no further fast retry should happen
     * for [outcome] at that attempt.
     */
    fun retryDelayMs(outcome: Outcome, attempt: Int): Long? {
        if (outcome == Outcome.DIALABLE || outcome == Outcome.NO_CHARACTERISTIC) return null
        if (attempt < 1 || attempt >= MAX_ATTEMPTS) return null
        // 500ms doubling to an 8s ceiling: total fast-retry window ~23s,
        // long enough for a peer still starting its listener, short enough
        // that a genuinely L2CAP-less peer reaches fallback promptly.
        return minOf(500L shl (attempt - 1), 8_000L)
    }

    fun shouldRetry(outcome: Outcome, attempt: Int): Boolean =
        retryDelayMs(outcome, attempt) != null
}
