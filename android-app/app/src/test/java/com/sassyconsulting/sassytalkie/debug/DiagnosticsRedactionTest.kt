// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsRedactionTest {

    private val room = "788fed7c-3441-44e9-a4fe-01c8a98decf8"

    @Test
    fun logLineKeepsOnlyTheRoomPrefix() {
        val json = """{"transport":"Cellular","relay":{"state":"connected","room":"$room","queued":3}}"""
        val logged = DiagnosticsCollector.redactRoomForLog(json)
        assertFalse(logged.contains(room))
        assertTrue(logged.contains(""""room":"788fed7c""""))
        // Everything else is untouched.
        assertTrue(logged.contains(""""state":"connected""""))
        assertTrue(logged.contains(""""queued":3"""))
    }

    @Test
    fun shortEmptyAndMissingRoomsPassThrough() {
        val short = """{"relay":{"room":"abc"}}"""
        assertEquals(short, DiagnosticsCollector.redactRoomForLog(short))
        val empty = """{"relay":{"room":""}}"""
        assertEquals(empty, DiagnosticsCollector.redactRoomForLog(empty))
        val none = """{"relay":{"state":"idle"}}"""
        assertEquals(none, DiagnosticsCollector.redactRoomForLog(none))
    }

    @Test
    fun theParserKeepsWhatNativeSentAndMatchingUsesPrefixes() {
        // Native stats now carry only the prefix; the room-match check
        // compares prefixes on both sides so it still says YES.
        val stats = DiagnosticsCollector.parseCellularStats("""{"state":"connected","room":"$room"}""")
        assertEquals(room, stats.room)
        assertEquals(
            DiagnosticsCollector.roomPrefix(room),
            DiagnosticsCollector.roomPrefix(stats.room.take(8)),
        )
    }

    @Test
    fun shareableDumpRedactsEverySessionAndRoomId() {
        val other = "a1b2c3d4-0000-4000-8000-123456789abc"
        val json = """{
  "session_id": "$room",
  "channels": [{"session_id":"$other","room_id": "$other"}],
  "room":"$room"
}"""
        val out = DiagnosticsCollector.redactRoomIds(json)
        assertFalse(out.contains(room))
        assertFalse(out.contains(other))
        assertTrue(out.contains(""""session_id": "788fed7c""""))
        assertTrue(out.contains(""""room_id": "a1b2c3d4""""))
    }

    @Test
    fun redactedNativeRoomMatchesFullSessionId() {
        assertTrue(DiagnosticsCollector.roomsMatch(room, room.take(8) + "\u2026") == true)
        // Short ids are redacted to half their length natively.
        assertTrue(DiagnosticsCollector.roomsMatch("abcdefghijkl", "abcdef\u2026") == true)
        assertTrue(DiagnosticsCollector.roomsMatch(room, "ffffffff\u2026") == false)
        assertTrue(DiagnosticsCollector.roomsMatch(null, "abc\u2026") == null)
        assertTrue(DiagnosticsCollector.roomsMatch(room, "") == null)
    }
}
