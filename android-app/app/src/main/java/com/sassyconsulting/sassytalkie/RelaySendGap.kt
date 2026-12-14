// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * Decides whether the relay has already dropped our socket because we went
 * quiet.
 *
 * The relay closes any socket it has not heard from for 8 s, checking every
 * 2 s. Our heartbeats run on timers that stop while the phone is suspended, so
 * after a sleep the socket is gone on the relay's side while OkHttp still
 * reports it open: the close only surfaces when the reader thread gets to run,
 * or on a missed protocol pong up to 30 s later. Frames sent in between vanish,
 * and a wake push that asked "are we connected?" was told yes and did nothing.
 *
 * A gap in our own sends is proof enough. Times are elapsed-realtime
 * milliseconds, which keep counting through sleep.
 */
internal object RelaySendGap {
    /** Relay reap threshold (8 s) plus one sweep interval (2 s). */
    const val REAPED_AFTER_MS = 10_000L

    fun reaped(lastSendElapsedMs: Long, nowElapsedMs: Long): Boolean =
        lastSendElapsedMs > 0L && nowElapsedMs - lastSendElapsedMs >= REAPED_AFTER_MS
}
