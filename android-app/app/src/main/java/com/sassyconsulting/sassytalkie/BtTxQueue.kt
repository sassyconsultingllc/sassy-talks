// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * Bounded per-peer Bluetooth TX queue (pure logic, JVM-testable).
 *
 * One queue per peer socket, drained by that peer's own writer thread, so a
 * slow / dead / hostile peer that stops reading can only fill its own queue —
 * it can no longer head-of-line block the TX pump or the other peers.
 *
 * Policy:
 *  - At most [capacity] frames are held. When full, the oldest *droppable*
 *    (audio) frame is evicted to make room; if nothing queued is droppable,
 *    an incoming droppable frame is itself dropped. Non-droppable control
 *    frames (probe / channel-sync) are never evicted by audio.
 *  - Every frame carries an age limit. [poll] discards frames older than
 *    their limit instead of writing stale audio seconds late: on a reliable
 *    stream, loss must become a gap, not latency.
 *
 * All times are caller-supplied milliseconds (any monotonic or wall clock,
 * used consistently) so tests need no sleeping.
 */
class BtTxQueue(private val capacity: Int) {

    init { require(capacity > 0) { "capacity must be positive" } }

    class Entry(
        val bytes: ByteArray,
        val enqueuedAtMs: Long,
        val maxAgeMs: Long,
        val droppable: Boolean,
    ) {
        fun isStale(nowMs: Long): Boolean = nowMs - enqueuedAtMs > maxAgeMs
    }

    private val entries = ArrayDeque<Entry>()

    /** Frames dropped by eviction, age expiry, or refusal. For logging/tests. */
    var droppedCount: Long = 0L
        private set

    @Synchronized
    fun size(): Int = entries.size

    /**
     * Offer a frame. Returns true if it was queued. When the queue is full
     * the oldest droppable frame is evicted first (drop-oldest: for live
     * audio the newest frame is worth more than the oldest).
     */
    @Synchronized
    fun offer(bytes: ByteArray, nowMs: Long, maxAgeMs: Long, droppable: Boolean): Boolean {
        if (entries.size >= capacity) {
            val victim = entries.firstOrNull { it.droppable }
            if (victim != null) {
                entries.remove(victim)
                droppedCount++
            } else if (droppable) {
                // Full of control frames: refuse the audio rather than
                // evicting control traffic.
                droppedCount++
                return false
            } else {
                // Full of control frames and this is control too: evict the
                // oldest overall so the queue stays bounded no matter what.
                entries.removeFirst()
                droppedCount++
            }
        }
        entries.addLast(Entry(bytes, nowMs, maxAgeMs, droppable))
        (this as Object).notifyAll()
        return true
    }

    /**
     * Take the next frame that is still fresh at [nowMs], discarding (and
     * counting) every stale frame ahead of it. Null when nothing fresh is
     * queued.
     */
    @Synchronized
    fun poll(nowMs: Long): Entry? {
        while (true) {
            val head = entries.firstOrNull() ?: return null
            entries.removeFirst()
            if (head.isStale(nowMs)) {
                droppedCount++
                continue
            }
            return head
        }
    }

    /**
     * Like [poll], but waits up to [timeoutMs] for a frame to arrive so the
     * writer thread sleeps instead of spinning. [nowMs] is re-read after
     * every wakeup so age expiry uses fresh time.
     */
    @Synchronized
    fun awaitPoll(timeoutMs: Long, nowMs: () -> Long): Entry? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            poll(nowMs())?.let { return it }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            (this as Object).wait(remaining)
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        (this as Object).notifyAll()
    }
}

/**
 * Single-pump generation guard (pure logic, JVM-testable).
 *
 * The TX pump used to be gated by a bare boolean: stop flipped it off, the
 * next press flipped it on and spawned a second pump, and the first pump —
 * once its blocked write returned — saw the flag on again and kept looping,
 * so two pumps pulled frames and reordered them. With generations, stopping
 * (or starting) invalidates every earlier pump: a superseded pump observes
 * that its generation is no longer current and exits without touching the
 * shared running flag.
 */
class TxPumpGeneration {
    private var current: Long = 0L

    /** Begin a new pump generation, invalidating any previous pump. */
    @Synchronized
    fun begin(): Long = ++current

    /** Invalidate the running pump (PTT release / shutdown). */
    @Synchronized
    fun invalidate() {
        current++
    }

    @Synchronized
    fun isCurrent(generation: Long): Boolean = generation == current
}
