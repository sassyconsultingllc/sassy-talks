// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryExemptionPolicyTest {
    @Test fun `already exempt never prompts`() {
        assertFalse(BatteryExemptionPolicy.shouldPrompt(true, 0L, 1_000L))
    }

    @Test fun `not exempt and never dismissed prompts`() {
        assertTrue(BatteryExemptionPolicy.shouldPrompt(false, 0L, 1_000L))
    }

    @Test fun `recent dismissal suppresses prompt`() {
        assertFalse(
            BatteryExemptionPolicy.shouldPrompt(false, 1_000L, 2_000L)
        )
    }

    @Test fun `dismissal older than reask window prompts again`() {
        assertTrue(
            BatteryExemptionPolicy.shouldPrompt(
                false, 1_000L, 1_000L + BatteryExemptionPolicy.REASK_AFTER_MS,
            )
        )
    }
}
