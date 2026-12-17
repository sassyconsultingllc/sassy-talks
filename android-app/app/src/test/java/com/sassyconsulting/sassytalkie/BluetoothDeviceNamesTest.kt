// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothDeviceNamesTest {
    @Test fun `name is used when readable`() {
        assertEquals("Pixel", safeNameOrAddress({ "Pixel" }, "AA:BB"))
    }
    @Test fun `null or blank name falls back to address`() {
        assertEquals("AA:BB", safeNameOrAddress({ null }, "AA:BB"))
        assertEquals("AA:BB", safeNameOrAddress({ "  " }, "AA:BB"))
    }
    @Test fun `revoked permission degrades to address instead of throwing`() {
        assertEquals("AA:BB", safeNameOrAddress({ throw SecurityException("revoked") }, "AA:BB"))
    }
}
