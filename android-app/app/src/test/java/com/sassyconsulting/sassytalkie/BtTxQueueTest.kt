// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtTxQueueTest {

    private fun frame(n: Int) = byteArrayOf(n.toByte())

    @Test
    fun fifoOrderPreserved() {
        val q = BtTxQueue(capacity = 4)
        q.offer(frame(1), nowMs = 0, maxAgeMs = 500, droppable = true)
        q.offer(frame(2), nowMs = 20, maxAgeMs = 500, droppable = true)
        assertEquals(1, q.poll(nowMs = 30)?.bytes?.get(0)?.toInt())
        assertEquals(2, q.poll(nowMs = 40)?.bytes?.get(0)?.toInt())
        assertNull(q.poll(nowMs = 50))
    }

    @Test
    fun fullQueueDropsOldestAudioNotNewest() {
        val q = BtTxQueue(capacity = 3)
        for (n in 1..3) q.offer(frame(n), nowMs = n * 20L, maxAgeMs = 10_000, droppable = true)
        // A peer that stopped reading: queue stays bounded, oldest goes.
        assertTrue(q.offer(frame(4), nowMs = 80, maxAgeMs = 10_000, droppable = true))
        assertEquals(3, q.size())
        assertEquals(1L, q.droppedCount)
        assertEquals(2, q.poll(nowMs = 90)?.bytes?.get(0)?.toInt())
        assertEquals(3, q.poll(nowMs = 90)?.bytes?.get(0)?.toInt())
        assertEquals(4, q.poll(nowMs = 90)?.bytes?.get(0)?.toInt())
    }

    @Test
    fun staleAudioIsDiscardedAtPollNotWrittenLate() {
        val q = BtTxQueue(capacity = 8)
        q.offer(frame(1), nowMs = 0, maxAgeMs = 500, droppable = true)
        q.offer(frame(2), nowMs = 400, maxAgeMs = 500, droppable = true)
        // Writer was blocked for 600 ms: frame 1 is stale, frame 2 is not.
        assertEquals(2, q.poll(nowMs = 600)?.bytes?.get(0)?.toInt())
        assertEquals(1L, q.droppedCount)
        assertNull(q.poll(nowMs = 2_000))
    }

    @Test
    fun audioNeverEvictsControlFrames() {
        val q = BtTxQueue(capacity = 2)
        q.offer(frame(10), nowMs = 0, maxAgeMs = 10_000, droppable = false)
        q.offer(frame(11), nowMs = 0, maxAgeMs = 10_000, droppable = false)
        assertFalse(q.offer(frame(12), nowMs = 10, maxAgeMs = 500, droppable = true))
        assertEquals(10, q.poll(nowMs = 20)?.bytes?.get(0)?.toInt())
        assertEquals(11, q.poll(nowMs = 20)?.bytes?.get(0)?.toInt())
    }

    @Test
    fun controlEvictsOldestAudioWhenFull() {
        val q = BtTxQueue(capacity = 2)
        q.offer(frame(1), nowMs = 0, maxAgeMs = 10_000, droppable = true)
        q.offer(frame(2), nowMs = 0, maxAgeMs = 10_000, droppable = true)
        assertTrue(q.offer(frame(99), nowMs = 10, maxAgeMs = 10_000, droppable = false))
        assertEquals(2, q.poll(nowMs = 20)?.bytes?.get(0)?.toInt())
        assertEquals(99, q.poll(nowMs = 20)?.bytes?.get(0)?.toInt())
    }

    @Test
    fun supersededPumpGenerationCannotResume() {
        val gen = TxPumpGeneration()
        val first = gen.begin()
        assertTrue(gen.isCurrent(first))
        // PTT release, then a new press before the first pump unblocks.
        gen.invalidate()
        assertFalse(gen.isCurrent(first))
        val second = gen.begin()
        assertTrue(gen.isCurrent(second))
        // The first pump finally unblocks: still superseded, must exit.
        assertFalse(gen.isCurrent(first))
    }
}
