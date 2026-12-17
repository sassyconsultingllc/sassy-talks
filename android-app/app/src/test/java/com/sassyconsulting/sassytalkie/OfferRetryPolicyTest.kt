// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferRetryPolicyTest {

    @Test
    fun psmZeroRetriesWithBoundedBackoff() {
        // psm=0 is what a peer publishes before its listener is up; it must
        // not mark the peer L2CAP-unsupported on first sight.
        val delays = (1 until OfferRetryPolicy.MAX_ATTEMPTS).map { attempt ->
            OfferRetryPolicy.retryDelayMs(OfferRetryPolicy.Outcome.NOT_LISTENING_YET, attempt)
        }
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 8_000L), delays)
        assertNull(
            OfferRetryPolicy.retryDelayMs(
                OfferRetryPolicy.Outcome.NOT_LISTENING_YET,
                OfferRetryPolicy.MAX_ATTEMPTS
            )
        )
    }

    @Test
    fun readErrorRetriesLikePsmZero() {
        assertTrue(OfferRetryPolicy.shouldRetry(OfferRetryPolicy.Outcome.READ_ERROR, 1))
        assertFalse(
            OfferRetryPolicy.shouldRetry(
                OfferRetryPolicy.Outcome.READ_ERROR,
                OfferRetryPolicy.MAX_ATTEMPTS
            )
        )
    }

    @Test
    fun missingCharacteristicFallsBackImmediately() {
        // No characteristic in a complete service table = older build.
        // Retrying would only delay the RFCOMM fallback.
        assertNull(OfferRetryPolicy.retryDelayMs(OfferRetryPolicy.Outcome.NO_CHARACTERISTIC, 1))
        assertFalse(OfferRetryPolicy.shouldRetry(OfferRetryPolicy.Outcome.NO_CHARACTERISTIC, 1))
    }

    @Test
    fun dialableOfferNeverRetries() {
        assertNull(OfferRetryPolicy.retryDelayMs(OfferRetryPolicy.Outcome.DIALABLE, 1))
    }

    @Test
    fun periodicRereadIsSlowEnoughNotToJamTheRadio() {
        assertTrue(OfferRetryPolicy.PERIODIC_REREAD_MS >= 30_000L)
    }
}
