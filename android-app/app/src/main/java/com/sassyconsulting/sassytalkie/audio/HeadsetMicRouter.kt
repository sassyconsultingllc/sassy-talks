// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie.audio

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Pure policy for Bluetooth headset-mic routing, JVM-testable.
 * Device type integers match [android.media.AudioDeviceInfo] (see RxOutputPolicy).
 */
object HeadsetMicPolicy {
    /** Communication-device types that carry a headset microphone. */
    val BT_MIC_TYPES = intArrayOf(
        RxOutputPolicy.TYPE_BLUETOOTH_SCO,
        RxOutputPolicy.TYPE_BLE_HEADSET,
    )

    fun hasBluetoothMicDevice(commDeviceTypes: IntArray): Boolean =
        commDeviceTypes.any { it in BT_MIC_TYPES }

    /**
     * Engage only during a burst (TX or RX stay-hot) and only when a BT
     * headset mic is actually present. Idle: never hold SCO/comm device —
     * the line stays free. The speakerphone preference governs the built-in
     * sink only; like RxOutputPolicy, a connected external accessory wins
     * over it, and the user can change that by disconnecting the accessory
     * or toggling speakerphone for built-in routing. Not hard-forced: with
     * no BT mic device this is a no-op and capture stays on the phone mic.
     */
    fun shouldEngage(burstActive: Boolean, commDeviceTypes: IntArray): Boolean =
        burstActive && hasBluetoothMicDevice(commDeviceTypes)
}

/**
 * Pins the Bluetooth headset as the communication device during bursts so
 * capture uses the headset mic (and RX stays in the earpiece), then releases
 * it so the line is free when idle.
 *
 * Why this is needed: live capture is native (SassyTalkNative.pttStart) and
 * RX routing is native too; nothing called startBluetoothSco /
 * setCommunicationDevice for a headset, so TX captured the phone mic while
 * RX played in the earpiece. Setting the communication device before
 * pttStart (onTxStateChanged fires before the READY_ACK wait) makes the
 * native AudioRecord follow the headset. Capture source for the dormant
 * Kotlin pipeline is handled in DeviceQuirks.sourceChainFor.
 *
 * API 31+: AudioManager.setCommunicationDevice(BT SCO / BLE headset from
 * availableCommunicationDevices), clearCommunicationDevice on release.
 * API <31: startBluetoothSco() + isBluetoothScoOn, stopBluetoothSco() on
 * release. All calls guarded; failure degrades to phone mic, never crashes.
 * Main-thread only (WalkieService burst state is main-thread owned).
 */
class HeadsetMicRouter(context: Context) {

    private val am: AudioManager? =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var engaged = false

    val isEngaged: Boolean get() = engaged

    fun engage() {
        val mgr = am ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val types = mgr.availableCommunicationDevices.map { it.type }.toIntArray()
                if (!HeadsetMicPolicy.shouldEngage(burstActive = true, types)) return
                val device = mgr.availableCommunicationDevices.firstOrNull {
                    it.type in HeadsetMicPolicy.BT_MIC_TYPES
                } ?: return
                if (mgr.setCommunicationDevice(device)) {
                    engaged = true
                    Log.i(TAG, "BT headset pinned as communication device (type=${device.type})")
                }
            } else {
                @Suppress("DEPRECATION")
                if (!mgr.isBluetoothScoAvailableOffCall) return
                @Suppress("DEPRECATION")
                mgr.startBluetoothSco()
                @Suppress("DEPRECATION")
                mgr.isBluetoothScoOn = true
                engaged = true
                Log.i(TAG, "Bluetooth SCO started for headset mic")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "headset mic engage failed: ${t.message}")
        }
    }

    fun release() {
        if (!engaged) return
        engaged = false
        val mgr = am ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                mgr.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                mgr.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                mgr.stopBluetoothSco()
            }
            Log.i(TAG, "BT headset communication device released (line free)")
        } catch (t: Throwable) {
            Log.w(TAG, "headset mic release failed: ${t.message}")
        }
    }

    private companion object {
        const val TAG = "HeadsetMic"
    }
}
