// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * Fragmentation for sealed control frames that do not fit one ATT write.
 *
 * A GATT write carries at most `mtu - 3` bytes. Sealed control frames are
 * ~130 bytes, so a peer that grants a small MTU (the 23-byte default allows
 * only 20 bytes) used to truncate or refuse heartbeat / PTT_START_V2 /
 * EOT_ACK while the audio socket still formed. Frames that fit the granted
 * MTU are sent exactly as before, unfragmented, so a peer running an older
 * build sees byte-identical traffic whenever the MTU is large enough — the
 * only case that ever worked. Only a frame that cannot fit is split, and
 * that frame could not have crossed intact to an old peer anyway.
 *
 * Fragment wire layout (6-byte header + payload):
 * `[0xF0][0x46 'F'][seq:u16 LE][index:u8][count:u8][payload...]`
 *
 * The magic cannot collide with a real control frame: legacy opcodes are
 * 0x01-0x05 and every TLV/authenticated frame starts with an opcode in the
 * 0x10 range. An old peer that receives a fragment rejects it as an unknown
 * unauthenticated opcode instead of acting on a truncated frame.
 */
internal object GattControlFragmenter {

    const val HEADER_BYTES = 6
    /** ATT write payload is mtu - 3 (opcode + attribute handle). */
    const val ATT_OVERHEAD_BYTES = 3
    const val DEFAULT_MTU = 23
    /** Reassembly cap: sealed hybrid-handshake frames are ~1.3 KB. */
    const val MAX_FRAME_BYTES = 8192
    private const val MAX_FRAGMENTS = 255
    private const val MAGIC_0: Byte = 0xF0.toByte()
    private const val MAGIC_1: Byte = 0x46 // 'F'

    fun isFragment(bytes: ByteArray): Boolean =
        bytes.size >= HEADER_BYTES && bytes[0] == MAGIC_0 && bytes[1] == MAGIC_1

    /**
     * Split [frame] for a peer that granted [mtu]. Returns the frame itself
     * (single element, unchanged) when it fits, the fragments in order when
     * it does not, or null when it cannot be carried at this MTU at all
     * (caller must fail the send, never truncate).
     */
    fun fragment(frame: ByteArray, mtu: Int, seq: Int): List<ByteArray>? {
        val payloadCapacity = mtu - ATT_OVERHEAD_BYTES
        if (payloadCapacity <= 0) return null
        if (frame.size <= payloadCapacity) return listOf(frame)
        if (frame.size > MAX_FRAME_BYTES) return null
        val chunkCapacity = payloadCapacity - HEADER_BYTES
        if (chunkCapacity <= 0) return null
        val count = (frame.size + chunkCapacity - 1) / chunkCapacity
        if (count > MAX_FRAGMENTS) return null
        return (0 until count).map { index ->
            val start = index * chunkCapacity
            val end = minOf(start + chunkCapacity, frame.size)
            ByteArray(HEADER_BYTES + (end - start)).also { out ->
                out[0] = MAGIC_0
                out[1] = MAGIC_1
                out[2] = (seq and 0xFF).toByte()
                out[3] = ((seq shr 8) and 0xFF).toByte()
                out[4] = index.toByte()
                out[5] = count.toByte()
                frame.copyInto(out, HEADER_BYTES, start, end)
            }
        }
    }
}

/**
 * Reassembles fragments from one peer. One instance per peer address; not
 * thread-safe, callers serialize (GATT callbacks and server write requests
 * for a peer are delivered on binder threads, so BleSignalingService
 * synchronizes on the instance).
 *
 * A partial frame is dropped when a newer seq starts, when it is older than
 * [timeoutMs], or when fragments disagree about the fragment count. The
 * total size is capped so a hostile peer cannot grow memory with fragments
 * that never complete.
 */
internal class GattControlReassembler(
    private val timeoutMs: Long = 5_000L,
    private val maxFrameBytes: Int = GattControlFragmenter.MAX_FRAME_BYTES
) {
    private var seq: Int = -1
    private var count: Int = 0
    private var startedAtMs: Long = 0L
    private var received: Int = 0
    private var totalBytes: Int = 0
    private var parts: Array<ByteArray?> = emptyArray()

    /**
     * Feed one received write. Returns the complete frame (the write itself
     * when unfragmented), or null while a fragmented frame is incomplete or
     * was rejected.
     */
    fun accept(bytes: ByteArray, nowMs: Long): ByteArray? {
        if (!GattControlFragmenter.isFragment(bytes)) {
            reset()
            return bytes
        }
        val fragSeq = (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8)
        val index = bytes[4].toInt() and 0xFF
        val fragCount = bytes[5].toInt() and 0xFF
        if (fragCount == 0 || index >= fragCount) {
            reset()
            return null
        }
        val expired = seq != -1 && nowMs - startedAtMs > timeoutMs
        if (fragSeq != seq || expired) {
            // A new frame supersedes any partial one: fragments of two
            // frames are never interleaved by the sender's op queue, so a
            // seq change means the old frame lost a fragment for good.
            seq = fragSeq
            count = fragCount
            startedAtMs = nowMs
            received = 0
            totalBytes = 0
            parts = arrayOfNulls(fragCount)
        } else if (fragCount != count) {
            reset()
            return null
        }
        if (parts[index] == null) {
            val payload = bytes.copyOfRange(GattControlFragmenter.HEADER_BYTES, bytes.size)
            totalBytes += payload.size
            if (totalBytes > maxFrameBytes) {
                reset()
                return null
            }
            parts[index] = payload
            received++
        }
        if (received < count) return null
        val out = ByteArray(totalBytes)
        var offset = 0
        for (part in parts) {
            val p = part ?: run { reset(); return null }
            p.copyInto(out, offset)
            offset += p.size
        }
        reset()
        return out
    }

    private fun reset() {
        seq = -1
        count = 0
        received = 0
        totalBytes = 0
        parts = emptyArray()
    }
}

/**
 * Bounded FIFO for GATT operations. Android allows one outstanding GATT
 * operation per connection; anything beyond that is refused by the stack.
 * The bound keeps a wedged link from accumulating heartbeat frames forever:
 * offer() returning false is how the sender learns the frame was NOT
 * accepted, instead of counting a refused write as delivered.
 */
internal class BoundedOpQueue<T>(private val capacity: Int) {
    private val items = ArrayDeque<T>()

    val size: Int get() = items.size
    fun isEmpty(): Boolean = items.isEmpty()

    /** True when [item] was queued; false when the queue is full. */
    fun offer(item: T): Boolean {
        if (items.size >= capacity) return false
        items.addLast(item)
        return true
    }

    /** True when every item was queued; queues none of them otherwise. */
    fun offerAll(newItems: List<T>): Boolean {
        if (items.size + newItems.size > capacity) return false
        items.addAll(newItems)
        return true
    }

    fun peek(): T? = items.firstOrNull()
    fun poll(): T? = if (items.isEmpty()) null else items.removeFirst()
    fun clear() = items.clear()
}
