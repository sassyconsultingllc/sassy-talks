// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GattControlFragmentTest {

    private fun frame(size: Int): ByteArray =
        ByteArray(size) { i -> if (i == 0) 0x20 else (i % 251).toByte() }

    @Test
    fun frameThatFitsGrantedMtuIsSentUnfragmented() {
        val f = frame(130)
        val out = GattControlFragmenter.fragment(f, mtu = 517, seq = 7)
        assertEquals(1, out!!.size)
        assertArrayEquals(f, out[0])
        assertFalse(GattControlFragmenter.isFragment(out[0]))
    }

    @Test
    fun legacyOneByteCommandFitsDefaultMtu() {
        val out = GattControlFragmenter.fragment(byteArrayOf(0x01), mtu = 23, seq = 0)
        assertEquals(1, out!!.size)
        assertArrayEquals(byteArrayOf(0x01), out[0])
    }

    @Test
    fun sealedFrameFragmentsAtDefaultMtuAndReassembles() {
        val f = frame(130)
        val fragments = GattControlFragmenter.fragment(f, mtu = 23, seq = 42)!!
        // 20-byte ATT payload, 6-byte header -> 14 payload bytes per fragment.
        assertEquals(10, fragments.size)
        assertTrue(fragments.all { it.size <= 20 })
        assertTrue(fragments.all { GattControlFragmenter.isFragment(it) })

        val reassembler = GattControlReassembler()
        var result: ByteArray? = null
        for ((i, fragment) in fragments.withIndex()) {
            result = reassembler.accept(fragment, nowMs = 1_000L + i)
            if (i < fragments.lastIndex) assertNull(result)
        }
        assertArrayEquals(f, result)
    }

    @Test
    fun outOfOrderAndDuplicateFragmentsReassemble() {
        val f = frame(200)
        val fragments = GattControlFragmenter.fragment(f, mtu = 64, seq = 3)!!
        val reassembler = GattControlReassembler()
        var result: ByteArray? = null
        for (fragment in fragments.reversed() + fragments.first()) {
            val r = reassembler.accept(fragment, nowMs = 0L)
            if (r != null) result = r
        }
        assertArrayEquals(f, result)
    }

    @Test
    fun unfragmentedFramePassesThroughAndDropsPartial() {
        val fragments = GattControlFragmenter.fragment(frame(130), mtu = 23, seq = 1)!!
        val reassembler = GattControlReassembler()
        assertNull(reassembler.accept(fragments[0], nowMs = 0L))
        val legacy = byteArrayOf(0x02)
        assertArrayEquals(legacy, reassembler.accept(legacy, nowMs = 1L))
        // The abandoned partial must not complete later.
        var result: ByteArray? = null
        for (fragment in fragments.drop(1)) {
            result = reassembler.accept(fragment, nowMs = 2L) ?: result
        }
        assertNull(result)
    }

    @Test
    fun newerSeqSupersedesPartialFrame() {
        val first = GattControlFragmenter.fragment(frame(130), mtu = 23, seq = 1)!!
        val secondFrame = frame(90)
        val second = GattControlFragmenter.fragment(secondFrame, mtu = 23, seq = 2)!!
        val reassembler = GattControlReassembler()
        assertNull(reassembler.accept(first[0], nowMs = 0L))
        var result: ByteArray? = null
        for (fragment in second) {
            result = reassembler.accept(fragment, nowMs = 10L) ?: result
        }
        assertArrayEquals(secondFrame, result)
    }

    @Test
    fun expiredPartialFrameIsDropped() {
        val f = frame(130)
        val fragments = GattControlFragmenter.fragment(f, mtu = 23, seq = 9)!!
        val reassembler = GattControlReassembler(timeoutMs = 5_000L)
        assertNull(reassembler.accept(fragments[0], nowMs = 0L))
        // Rest arrives after the timeout: the partial restarts from these
        // fragments alone and cannot complete without fragment 0.
        var result: ByteArray? = null
        for (fragment in fragments.drop(1)) {
            result = reassembler.accept(fragment, nowMs = 6_000L) ?: result
        }
        assertNull(result)
        // Re-sending fragment 0 within the new window completes it.
        assertArrayEquals(f, reassembler.accept(fragments[0], nowMs = 6_100L))
    }

    @Test
    fun inconsistentFragmentCountIsRejected() {
        val fragments = GattControlFragmenter.fragment(frame(130), mtu = 23, seq = 5)!!
        val reassembler = GattControlReassembler()
        assertNull(reassembler.accept(fragments[0], nowMs = 0L))
        val lying = fragments[1].copyOf()
        lying[5] = 3 // count disagrees with the first fragment
        assertNull(reassembler.accept(lying, nowMs = 1L))
    }

    @Test
    fun oversizeFrameCannotBeFragmented() {
        val huge = frame(GattControlFragmenter.MAX_FRAME_BYTES + 1)
        assertNull(GattControlFragmenter.fragment(huge, mtu = 23, seq = 0))
    }

    @Test
    fun hybridSizedFrameFragmentsWithinCountLimit() {
        val f = frame(1_300)
        val fragments = GattControlFragmenter.fragment(f, mtu = 23, seq = 0)!!
        assertTrue(fragments.size <= 255)
        val reassembler = GattControlReassembler()
        var result: ByteArray? = null
        for (fragment in fragments) {
            result = reassembler.accept(fragment, nowMs = 0L) ?: result
        }
        assertArrayEquals(f, result)
    }
}

class BoundedOpQueueTest {

    @Test
    fun offerFailsWhenFullInsteadOfPretendingAcceptance() {
        val queue = BoundedOpQueue<Int>(capacity = 2)
        assertTrue(queue.offer(1))
        assertTrue(queue.offer(2))
        assertFalse(queue.offer(3))
        assertEquals(1, queue.poll())
        assertTrue(queue.offer(3))
        assertEquals(2, queue.poll())
        assertEquals(3, queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun offerAllIsAtomic() {
        val queue = BoundedOpQueue<Int>(capacity = 3)
        assertTrue(queue.offer(1))
        // A fragmented frame must queue whole or not at all.
        assertFalse(queue.offerAll(listOf(2, 3, 4)))
        assertEquals(1, queue.size)
        assertTrue(queue.offerAll(listOf(2, 3)))
        assertEquals(3, queue.size)
    }
}
