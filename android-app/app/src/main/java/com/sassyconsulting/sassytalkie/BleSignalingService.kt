// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-UXG5OV66QC2R
package com.sassyconsulting.sassytalkie

import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/**
 * BLE GATT signaling channel for SassyTalkie.
 *
 * Architecture: BLE = control plane, RFCOMM = data plane.
 * Like real radios: squelch tone (BLE) opens carrier (RFCOMM).
 *
 * Commands sent/received over BLE GATT characteristics:
 * - PTT_START (0x01): Sender is about to transmit audio
 * - PTT_STOP (0x02): Sender stopped transmitting
 * - READY_ACK (0x03): Receiver acknowledges, RFCOMM ready
 * - PING (0x04): Keepalive
 * - CHANNEL_SYNC (0x05 + channel byte): Channel update
 */
@android.annotation.SuppressLint("MissingPermission")
class BleSignalingService(
    private val context: Context,
    private val adapter: BluetoothAdapter
) {

    companion object {
        private const val TAG = "BLE.Signal"

        val SERVICE_UUID: UUID = UUID.fromString("b1a2e5d4-d5ab-7890-bede-fa12345678f0")
        val PTT_CHAR_UUID: UUID = UUID.fromString("b1a2e5d4-d5ab-7890-bede-fa12345678f1")
        val CHANNEL_CHAR_UUID: UUID = UUID.fromString("b1a2e5d4-d5ab-7890-bede-fa12345678f2")
        /** Read-only: this device's [L2capOffer] (audio channel PSM + tie-break nonce). */
        val L2CAP_CHAR_UUID: UUID = UUID.fromString("b1a2e5d4-d5ab-7890-bede-fa12345678f3")

        private const val OFFER_READ_RETRY_MS = 400L
        private const val OFFER_READ_MAX_ATTEMPTS = 10

        const val CMD_PTT_START: Byte = 0x01
        const val CMD_PTT_STOP: Byte = 0x02
        const val CMD_READY_ACK: Byte = 0x03
        const val CMD_PING: Byte = 0x04
        const val CMD_CHANNEL_SYNC: Byte = 0x05
    }

    interface Listener {
        fun onPttStartReceived(deviceAddress: String)
        fun onPttStopReceived(deviceAddress: String)
        fun onReadyAckReceived(deviceAddress: String)
        fun onPeerDiscovered(device: BluetoothDevice)
        fun onPeerLost(deviceAddress: String)
    }

    var listener: Listener? = null

    /**
     * Raw-frame callback (Task 2.2). When set, every write received on the PTT characteristic
     * (both legacy single-byte and new TLV frames) is forwarded here as (peerId, bytes).
     * The existing [Listener] methods are still invoked for backward compatibility.
     */
    var controlFrameCallback: ((peerId: String, bytes: ByteArray) -> Unit)? = null

    /** Supplies the offer we publish on [L2CAP_CHAR_UUID]; null = nothing to offer. */
    @Volatile internal var localL2capOffer: (() -> L2capOffer?)? = null
    /** A peer's offer was read: (device, psm, peerNonce). */
    @Volatile var l2capOfferCallback: ((BluetoothDevice, Int, Long) -> Unit)? = null
    /** The peer publishes no usable offer (older build, or not listening). */
    @Volatile var l2capUnavailableCallback: ((BluetoothDevice) -> Unit)? = null

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var highPriority = false

    private val advertising = AtomicBoolean(false)
    private val scanning = AtomicBoolean(false)
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private val connectedPeers = ConcurrentHashMap<String, BluetoothDevice>()
    private val peerGattClients = ConcurrentHashMap<String, BluetoothGatt>()
    /** Addresses with an in-flight connectGatt that has not yet reached a terminal
     *  state. Guards against a connect storm: onScanResult fires repeatedly at
     *  SCAN_MODE_LOW_LATENCY, so without this several connectGatt calls would race
     *  before peerGattClients is populated by the first STATE_CONNECTED callback. */
    private val connectingPeers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // —— GATT Server (receives commands from peers) ——

    fun startServer() {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return

        val pttChar = BluetoothGattCharacteristic(
            PTT_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        // Add CCCD descriptor so clients can subscribe to notifications
        val cccd = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        pttChar.addDescriptor(cccd)

        val channelChar = BluetoothGattCharacteristic(
            CHANNEL_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        val l2capChar = BluetoothGattCharacteristic(
            L2CAP_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(pttChar)
        service.addCharacteristic(channelChar)
        service.addCharacteristic(l2capChar)

        gattServer = try {
            manager.openGattServer(context, gattServerCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "openGattServer blocked, Bluetooth permission revoked: ${e.message}")
            null
        }
        try { gattServer?.addService(service) } catch (e: SecurityException) {
            Log.w(TAG, "addService blocked, Bluetooth permission revoked: ${e.message}")
        }

        Log.i(TAG, "GATT server started")
    }

    fun stopServer() {
        gattServer?.close()
        gattServer = null
        Log.i(TAG, "GATT server stopped")
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedPeers[device.address] = device

                Log.i(TAG, "BLE peer connected: ${device.safeName()}")
                listener?.onPeerDiscovered(device)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedPeers.remove(device.address)
                listener?.onPeerLost(device.address)

                Log.i(TAG, "BLE peer disconnected: ${device.address}")
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean,
            offset: Int, value: ByteArray?
        ) {
            if (characteristic.uuid == PTT_CHAR_UUID && value != null && value.isNotEmpty()) {
                // Route through the general control-frame dispatcher first (Task 2.2).
                // The dispatcher handles legacy opcodes by calling the Listener methods,
                // so we only fall back to direct Listener calls when no dispatcher is set.
                val cb = controlFrameCallback
                if (cb != null) {
                    cb(device.address, value)
                } else {
                    // Legacy fallback — no dispatcher wired up yet
                    when (value[0]) {
                        CMD_PTT_START -> {
                            Log.i(TAG, "\u2190 PTT_START from ${device.safeName()}")
                            listener?.onPttStartReceived(device.address)
                        }
                        CMD_PTT_STOP -> {
                            Log.i(TAG, "\u2190 PTT_STOP from ${device.safeName()}")
                            listener?.onPttStopReceived(device.address)
                        }
                        CMD_READY_ACK -> {
                            Log.i(TAG, "\u2190 READY_ACK from ${device.safeName()}")
                            listener?.onReadyAckReceived(device.address)
                        }
                    }
                }
            }

            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid != L2CAP_CHAR_UUID) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null)
                return
            }
            // psm 0 tells the reader we are not listening, so it falls back.
            val value = (localL2capOffer?.invoke() ?: L2capOffer(0, 0L)).encode()
            if (offset > value.size) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            gattServer?.sendResponse(
                device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                value.copyOfRange(offset, value.size)
            )
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean,
            offset: Int, value: ByteArray?
        ) {
            if (descriptor.uuid == CCCD_UUID) {
                descriptor.value = value
                Log.d(TAG, "CCCD write from ${device.safeName()}")
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }
    }

    // —— BLE Advertising (makes us discoverable) ——

    fun startAdvertising() {
        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.w(TAG, "BLE advertising not supported on this device")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0) // Advertise indefinitely
            .build()

        // The 31-byte legacy BLE advert packet cannot hold a 128-bit service UUID
        // (16B + 2B header) AND the device name; advertising with both set fails
        // with ADVERTISE_FAILED_DATA_TOO_LARGE (errorCode=1), so the service UUID
        // is never broadcast and no peer ever matches our scan filter. Drop the
        // device name from the primary advert — the peer can read it after GATT
        // connect via standard GAP queries.
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        try {
            advertiser?.startAdvertising(settings, data, advertiseCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "startAdvertising blocked, Bluetooth permission revoked: ${e.message}")
            advertising.set(false)
        }
        Log.i(TAG, "BLE advertising requested")
    }

    fun stopAdvertising() {
        if (advertising.getAndSet(false)) {
            try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: SecurityException) {}
            Log.i(TAG, "BLE advertising stopped")
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising.set(true)
            Log.i(TAG, "BLE advertising active")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "BLE advertising failed: error $errorCode")
            advertising.set(false)
        }
    }

    // —— BLE Scanning (discovers peers) ——

    fun startScanning() {
        scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            Log.w(TAG, "BLE scanner not available")
            return
        }

        // On Android < 12 (API < 31), BLE scan silently returns ZERO results unless
        // location services are switched on (separate from the runtime permission).
        // Surface a clear log so an empty-scan situation is diagnosable in the field.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
            val locationOn = try {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    lm.isLocationEnabled
                } else {
                    @Suppress("DEPRECATION")
                    android.provider.Settings.Secure.getInt(
                        context.contentResolver,
                        android.provider.Settings.Secure.LOCATION_MODE,
                        android.provider.Settings.Secure.LOCATION_MODE_OFF
                    ) != android.provider.Settings.Secure.LOCATION_MODE_OFF
                }
            } catch (e: Exception) {
                true // can't determine — don't block scanning
            }
            if (!locationOn) {
                Log.w(TAG, "Location services are OFF — BLE peer discovery will find NOTHING on Android < 12. Prompt the user to enable Location.")
            }
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            scanner?.startScan(listOf(filter), settings, scanCallback)
            scanning.set(true)
        } catch (e: SecurityException) {
            Log.w(TAG, "startScan blocked, Bluetooth permission revoked: ${e.message}")
            scanning.set(false)
        }
        Log.i(TAG, "BLE scanning started")
    }

    fun stopScanning() {
        if (scanning.getAndSet(false)) {
            try { scanner?.stopScan(scanCallback) } catch (_: SecurityException) {}
            Log.i(TAG, "BLE scanning stopped")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            if (!connectedPeers.containsKey(device.address)) {
                Log.i(TAG, "Discovered SassyTalkie peer: ${device.safeName()}")
                listener?.onPeerDiscovered(device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            // Without this the flag stayed true and discovery was silently dead
            // (2 = app registration failed, 6 = scanning too frequently).
            scanning.set(false)
            Log.e(TAG, "BLE scan FAILED: error $errorCode — no peers will be discovered until restarted")
        }
    }

    // —— Send Commands to Peers ——

    fun broadcastPttStart() {
        broadcastCommand(CMD_PTT_START, "PTT_START")
    }

    fun broadcastPttStop() {
        broadcastCommand(CMD_PTT_STOP, "PTT_STOP")
    }

    fun sendReadyAck(deviceAddress: String) {
        sendCommandToPeer(deviceAddress, CMD_READY_ACK, "READY_ACK")
    }

    // —— Task 2.2: multi-byte control frame send helpers ——

    /**
     * Broadcast an arbitrary TLV control frame to all connected BLE peers.
     * Used by the heartbeat loop in PttCoordinator.
     */
    /** @return how many peers' GATT stacks accepted the write (0 = nobody got it). */
    fun broadcastControl(bytes: ByteArray): Int {
        val protected = protectControl(bytes) ?: return 0
        val count = peerGattClients.size
        Log.d(TAG, "\u2192 broadcastControl ${protected.size}B to $count BLE peers")
        var accepted = 0
        for ((address, gatt) in peerGattClients) {
            if (writeBytes(gatt, protected, address)) accepted++
        }
        return accepted
    }

    /**
     * Send an arbitrary TLV control frame to a single peer.
     * Used for heartbeat echo and targeted Capabilities delivery.
     */
    fun sendControl(peerId: String, bytes: ByteArray): Boolean {
        val gatt = peerGattClients[peerId] ?: run {
            Log.w(TAG, "No GATT client for $peerId, cannot sendControl")
            return false
        }
        val protected = protectControl(bytes) ?: return false
        return writeBytes(gatt, protected, peerId)
    }

    /** True when [address] is a BLE peer we can write a control frame to. */
    fun hasControlLink(address: String): Boolean = peerGattClients.containsKey(address)

    private fun protectControl(bytes: ByteArray): ByteArray? {
        if (bytes.firstOrNull() == ControlFrame.OP_AUTHENTICATED) return bytes
        val protected = AuthenticatedControlPlane.seal(bytes)
        if (protected == null) {
            Log.e(TAG, "Control send blocked: no authenticated room context")
        }
        return protected
    }

    private fun writeBytes(gatt: BluetoothGatt, bytes: ByteArray, address: String): Boolean {
        val service = gatt.getService(SERVICE_UUID)
        val char = service?.getCharacteristic(PTT_CHAR_UUID)
        if (char == null) {
            Log.w(TAG, "PTT char not found for $address in writeBytes")
            return false
        }
        val success = try {
            char.value = bytes
            gatt.writeCharacteristic(char)
        } catch (e: SecurityException) {
            // BLUETOOTH_CONNECT revoked mid-session: control write is a
            // no-op, caller counts it unaccepted; never crash the sender.
            Log.w(TAG, "writeBytes blocked (permission revoked?) for $address: ${e.message}")
            false
        }
        Log.d(TAG, "\u2192 writeBytes ${bytes.size}B to $address (success=$success)")
        return success
    }

    private fun broadcastCommand(cmd: Byte, label: String) {
        val count = peerGattClients.size
        Log.i(TAG, "\u2192 Broadcasting $label to $count BLE peers")
        for ((address, gatt) in peerGattClients) {
            writeCommand(gatt, cmd, address, label)
        }
    }

    private fun sendCommandToPeer(address: String, cmd: Byte, label: String) {
        val gatt = peerGattClients[address]
        if (gatt != null) {
            writeCommand(gatt, cmd, address, label)
        } else {
            Log.w(TAG, "No GATT client for $address, cannot send $label")
        }
    }

    private fun writeCommand(gatt: BluetoothGatt, cmd: Byte, address: String, label: String) {
        val service = gatt.getService(SERVICE_UUID)
        val char = service?.getCharacteristic(PTT_CHAR_UUID)
        if (char != null) {
            val success = try {
                char.value = byteArrayOf(cmd)
                gatt.writeCharacteristic(char)
            } catch (e: SecurityException) {
                Log.w(TAG, "$label blocked (permission revoked?) for $address: ${e.message}")
                false
            }
            Log.d(TAG, "\u2192 $label to $address (success=$success)")
        }
    }

    // —— Connect to a discovered peer's GATT server ——

    fun connectToPeer(device: BluetoothDevice) {
        if (peerGattClients.containsKey(device.address)) return
        // Claim the in-flight slot atomically; if another scan result already
        // started a connect to this address, bail out instead of racing a 2nd connectGatt.
        if (!connectingPeers.add(device.address)) return

        Log.i(TAG, "Connecting GATT client to ${device.safeName()}")
        val callback = object : BluetoothGattCallback() {

            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    peerGattClients[device.address] = gatt
                    connectedPeers[device.address] = device
                    connectingPeers.remove(device.address)
                    // Sealed control frames are ~130 bytes; the default 23-byte
                    // MTU cannot carry one. If the request cannot even be
                    // queued, onMtuChanged never fires, so discover now rather
                    // than leave the link connected but unusable.
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        // 2M PHY doubles airtime efficiency for the audio channel;
                        // the controller keeps 1M if the peer cannot do it.
                        gatt.setPreferredPhy(
                            BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK,
                            BluetoothDevice.PHY_OPTION_NO_PREFERRED
                        )
                    }
                    if (highPriority) gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    if (!gatt.requestMtu(517)) {
                        Log.w(TAG, "requestMtu rejected for ${device.address} — discovering at default MTU")
                        gatt.discoverServices()
                    }

                    Log.i(TAG, "GATT client connected to ${device.safeName()}")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val wasLinked = peerGattClients.remove(device.address) != null
                    connectedPeers.remove(device.address)
                    connectingPeers.remove(device.address)
                    gatt.close()

                    listener?.onPeerLost(device.address)
                    if (wasLinked) {
                        Log.i(TAG, "GATT client disconnected from ${device.address} (status=$status)")
                    } else {
                        // Never reached CONNECTED (status 133 / 62 / 8 are the
                        // usual ones). The running scan re-discovers and retries.
                        Log.w(TAG, "GATT connect to ${device.address} FAILED (status=$status)")
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                Log.i(TAG, "MTU changed to $mtu for ${gatt.device.address} (status=$status)")
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val svc = gatt.getService(SERVICE_UUID)
                    if (svc != null) {
                        Log.i(TAG, "BLE signaling channel ready with ${device.safeName()}")

                        // Enable notifications on PTT characteristic
                        val pttChar = svc.getCharacteristic(PTT_CHAR_UUID)
                        if (pttChar != null) {
                            gatt.setCharacteristicNotification(pttChar, true)
                            // Write CCCD descriptor to actually enable remote notifications
                            val desc = pttChar.getDescriptor(CCCD_UUID)
                            if (desc != null) {
                                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                // GATT runs one operation at a time: the offer
                                // read is issued from onDescriptorWrite.
                                if (gatt.writeDescriptor(desc)) return
                            }
                        }
                        readL2capOffer(gatt, 0)
                    }
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid == CCCD_UUID) readL2capOffer(gatt, 0)
            }

            @Deprecated("Deprecated in API 33; the framework still routes here")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
            ) {
                if (characteristic.uuid != L2CAP_CHAR_UUID) return
                val offer = if (status == BluetoothGatt.GATT_SUCCESS) L2capOffer.decode(characteristic.value) else null
                if (offer != null && offer.dialable) {
                    l2capOfferCallback?.invoke(device, offer.psm, offer.nonce)
                } else {
                    Log.i(TAG, "No usable L2CAP offer from ${device.address} (status=$status)")
                    l2capUnavailableCallback?.invoke(device)
                }
            }

            /**
             * Ask the peer which L2CAP channel carries its audio. A control
             * write (heartbeat) may be in flight, in which case the stack
             * refuses the read; retry briefly rather than lose the audio link.
             */
            private fun readL2capOffer(gatt: BluetoothGatt, attempt: Int) {
                if (peerGattClients[device.address] !== gatt) return // link went away
                val char = gatt.getService(SERVICE_UUID)?.getCharacteristic(L2CAP_CHAR_UUID)
                if (char == null) {
                    l2capUnavailableCallback?.invoke(device) // peer runs an older build
                    return
                }
                val readQueued = try {
                    gatt.readCharacteristic(char)
                } catch (e: SecurityException) {
                    Log.w(TAG, "L2CAP offer read blocked (permission revoked?) for ${device.address}: ${e.message}")
                    l2capUnavailableCallback?.invoke(device)
                    return
                }
                if (readQueued) return
                if (attempt >= OFFER_READ_MAX_ATTEMPTS) {
                    Log.w(TAG, "L2CAP offer read never accepted for ${device.address}")
                    l2capUnavailableCallback?.invoke(device)
                    return
                }
                handler.postDelayed({ readL2capOffer(gatt, attempt + 1) }, OFFER_READ_RETRY_MS)
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (characteristic.uuid == PTT_CHAR_UUID) {
                    val value = characteristic.value
                    if (value != null && value.isNotEmpty()) {
                        // Route through the general control-frame dispatcher (Task 2.2).
                        val cb = controlFrameCallback
                        if (cb != null) {
                            cb(device.address, value)
                        } else {
                            // Legacy fallback
                            when (value[0]) {
                                CMD_PTT_START -> listener?.onPttStartReceived(device.address)
                                CMD_PTT_STOP -> listener?.onPttStopReceived(device.address)
                                CMD_READY_ACK -> listener?.onReadyAckReceived(device.address)
                            }
                        }
                    }
                }
            }
        }
        // TRANSPORT_LE is mandatory here. The default (TRANSPORT_AUTO) lets the
        // stack choose BR/EDR for any address it believes is dual-mode — which
        // is every phone — and a classic page to an LE advertising address
        // never completes: the connect dies with status 133 and no link forms.
        val gatt = try {
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            // Permission revoked between scan result and connect: release the
            // in-flight slot so a later re-grant can retry, degrade to relay.
            connectingPeers.remove(device.address)
            Log.w(TAG, "connectGatt blocked (permission revoked?) for ${device.address}: ${e.message}")
            return
        }
        if (gatt == null) {
            connectingPeers.remove(device.address)
            Log.w(TAG, "connectGatt returned null for ${device.address}")
        }
    }

    /**
     * Short connection interval while audio is flowing, relaxed otherwise.
     * At the default interval a BLE link cannot carry 50 audio frames a
     * second; held high permanently it would cost idle battery for nothing.
     */
    fun setHighPriority(high: Boolean) {
        if (highPriority == high) return
        highPriority = high
        val priority = if (high) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        for ((address, gatt) in peerGattClients) {
            val ok = try { gatt.requestConnectionPriority(priority) } catch (_: Exception) { false }
            Log.d(TAG, "connection priority ${if (high) "HIGH" else "BALANCED"} for $address (ok=$ok)")
        }
    }

    // —— Lifecycle ——

    val blePeerCount: Int get() = connectedPeers.size
    val blePeers: List<BluetoothDevice> get() = connectedPeers.values.toList()
    /** Set of device addresses for all currently-connected BLE peers. */
    val blePeerAddresses: Set<String> get() = connectedPeers.keys.toSet()

    fun shutdown() {
        handler.removeCallbacksAndMessages(null)
        stopAdvertising()
        stopScanning()

        for ((_, gatt) in peerGattClients) {
            gatt.close()
        }

        peerGattClients.clear()
        connectedPeers.clear()
        connectingPeers.clear()
        stopServer()
    }
}
