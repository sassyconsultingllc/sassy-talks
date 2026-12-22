// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-ZZ4YKTDQKP5L
// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrollmentProofTest {
    @Test
    fun `enrollment tag matches the core test vector and gates by room and token`() {
        val room = "room-abcdefgh"
        val tag = EnrollmentProof.enrollmentTag("fleet-token-123", room)
        // Same vector as core/src/enrollment.rs (ENROLL_TAG_VECTOR).
        org.junit.Assert.assertEquals(
            "10d4ad82eb292b876bdcf1a1b9ab1cae2897cdd5a0f367b1c7110b3696fa4f80",
            tag,
        )
        assertTrue(EnrollmentProof.enrollmentTagAcceptable(null, room, null))
        assertTrue(EnrollmentProof.enrollmentTagAcceptable("fleet-token-123", room, tag))
        assertFalse(EnrollmentProof.enrollmentTagAcceptable("fleet-token-123", room, null))
        assertFalse(EnrollmentProof.enrollmentTagAcceptable("fleet-token-123", room, ""))
        assertFalse(EnrollmentProof.enrollmentTagAcceptable("fleet-token-123", "room-other123", tag))
        assertFalse(EnrollmentProof.enrollmentTagAcceptable("other-token", room, tag))
        // The old call site passed the required token as the presented one.
        assertFalse(EnrollmentProof.enrollmentTagAcceptable("fleet-token-123", room, "fleet-token-123"))
    }

    @Test
    fun `room id alone is not authorization`() {
        assertFalse(EnrollmentProof.joinAuthorized("room-id-long-enough", null, null, null))
        assertFalse(EnrollmentProof.joinAuthorized("room-id-long-enough", ByteArray(16), null, null))
        assertFalse(EnrollmentProof.joinAuthorized("short", ByteArray(32), null, null))
    }

    @Test
    fun `32-byte room secret authorizes when no enrollment token is required`() {
        assertTrue(EnrollmentProof.joinAuthorized("room-id-long-enough", ByteArray(32), null, null))
        assertTrue(EnrollmentProof.joinAuthorized("room-id-long-enough", ByteArray(32), "", ""))
    }

    @Test
    fun `mdm enrollment token mismatch is rejected`() {
        val secret = ByteArray(32) { 7 }
        assertFalse(
            EnrollmentProof.joinAuthorized(
                "room-id-long-enough",
                secret,
                "agency-token",
                "wrong-token-xx",
            ),
        )
        assertFalse(
            EnrollmentProof.joinAuthorized("room-id-long-enough", secret, "agency-token", null),
        )
        assertTrue(
            EnrollmentProof.joinAuthorized(
                "room-id-long-enough",
                secret,
                "agency-token",
                "agency-token",
            ),
        )
    }

    @Test
    fun `room secret proof round trips`() {
        val secret = ByteArray(32) { it.toByte() }
        val proof = EnrollmentProof.roomSecretProof(secret, "room-id-long-enough", "peer-a")
        assertNotNull(proof)
        assertTrue(
            EnrollmentProof.verifyRoomSecretProof(
                secret,
                "room-id-long-enough",
                "peer-a",
                proof!!,
            ),
        )
        assertFalse(
            EnrollmentProof.verifyRoomSecretProof(
                secret,
                "room-id-long-enough",
                "peer-b",
                proof,
            ),
        )
    }
}
