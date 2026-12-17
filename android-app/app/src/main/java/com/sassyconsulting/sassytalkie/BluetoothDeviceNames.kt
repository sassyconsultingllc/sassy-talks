// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import android.bluetooth.BluetoothDevice

/**
 * BluetoothDevice.name requires BLUETOOTH_CONNECT on API 31+. Init is
 * permission-gated, but the user can revoke that permission mid-session in
 * Settings; the next scan/RX/disconnect log line then threw SecurityException
 * in threads that only caught IOException and killed the process/thread.
 * safeName() degrades to the address instead. Never throws for a revoke.
 */
internal fun safeNameOrAddress(nameProvider: () -> String?, address: String): String =
    try {
        nameProvider()?.takeIf { it.isNotBlank() } ?: address
    } catch (_: SecurityException) {
        address
    }

internal fun BluetoothDevice.safeName(): String =
    safeNameOrAddress({ name }, address)
// Guards applied across the merged BT stack (#51-56).
