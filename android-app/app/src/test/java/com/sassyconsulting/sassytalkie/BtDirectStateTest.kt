// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BtDirectStateTest {
    @Test fun `android 7 to 9 is local too old`() {
        for (sdk in listOf(24, 26, 28)) {
            assertEquals(
                BtDirectState.LOCAL_ANDROID_TOO_OLD,
                BtDirectSupport.evaluate(sdkInt = sdk),
            )
        }
        assertTrue(BtDirectSupport.shouldExplain(BtDirectState.LOCAL_ANDROID_TOO_OLD))
    }

    @Test fun `android 10 plus with no peer evidence is supported`() {
        assertEquals(BtDirectState.SUPPORTED, BtDirectSupport.evaluate(sdkInt = 29))
        assertEquals(
            BtDirectState.SUPPORTED,
            BtDirectSupport.evaluate(sdkInt = 35, peerPsm = 0x41),
        )
        assertFalse(BtDirectSupport.shouldExplain(BtDirectState.SUPPORTED))
    }

    @Test fun `psm zero within grace is pending not unsupported`() {
        val state = BtDirectSupport.evaluate(
            sdkInt = 35, peerPsm = 0, peerUnsupportedSinceMs = 1_000L, nowMs = 5_000L,
        )
        assertEquals(BtDirectState.PEER_PENDING, state)
        assertFalse(BtDirectSupport.shouldExplain(state))
    }

    @Test fun `psm zero after grace is peer unsupported`() {
        val state = BtDirectSupport.evaluate(
            sdkInt = 35, peerPsm = 0, peerUnsupportedSinceMs = 1_000L,
            nowMs = 1_000L + BtDirectSupport.PEER_GRACE_MS,
        )
        assertEquals(BtDirectState.PEER_UNSUPPORTED, state)
        assertTrue(BtDirectSupport.shouldExplain(state))
    }

    @Test fun `dialable psm overrides earlier unsupported mark`() {
        assertEquals(
            BtDirectState.SUPPORTED,
            BtDirectSupport.evaluate(
                sdkInt = 35, peerPsm = 0x41,
                peerUnsupportedSinceMs = 1_000L, nowMs = 999_000L,
            ),
        )
    }
}
