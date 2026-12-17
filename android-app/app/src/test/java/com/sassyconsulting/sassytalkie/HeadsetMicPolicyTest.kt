// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import com.sassyconsulting.sassytalkie.audio.HeadsetMicPolicy
import com.sassyconsulting.sassytalkie.audio.RxOutputPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetMicPolicyTest {
    @Test fun `engages during burst with bluetooth sco headset`() {
        assertTrue(
            HeadsetMicPolicy.shouldEngage(
                burstActive = true,
                commDeviceTypes = intArrayOf(
                    RxOutputPolicy.TYPE_BUILTIN_SPEAKER,
                    RxOutputPolicy.TYPE_BLUETOOTH_SCO,
                ),
            )
        )
    }

    @Test fun `engages during burst with ble headset`() {
        assertTrue(
            HeadsetMicPolicy.shouldEngage(
                burstActive = true,
                commDeviceTypes = intArrayOf(RxOutputPolicy.TYPE_BLE_HEADSET),
            )
        )
    }

    @Test fun `never holds headset when idle`() {
        assertFalse(
            HeadsetMicPolicy.shouldEngage(
                burstActive = false,
                commDeviceTypes = intArrayOf(RxOutputPolicy.TYPE_BLUETOOTH_SCO),
            )
        )
    }

    @Test fun `no bluetooth mic means phone mic unchanged`() {
        assertFalse(
            HeadsetMicPolicy.shouldEngage(
                burstActive = true,
                commDeviceTypes = intArrayOf(
                    RxOutputPolicy.TYPE_BUILTIN_SPEAKER,
                    RxOutputPolicy.TYPE_BUILTIN_EARPIECE,
                    RxOutputPolicy.TYPE_BLUETOOTH_A2DP,
                ),
            )
        )
    }
}
