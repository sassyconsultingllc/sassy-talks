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
        /** requestMtu returned true but onMtuChanged never fires on some OEM
         *  stacks; without this, discoverServices is never called. */
        private const val MTU_CALLBACK_TIMEOUT_MS = 3_000L
        private const val DISCOVERY_MAX_ATTEMPTS = 5
        private const val SERVICE_ADD_MAX_ATTEMPTS = 3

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

    // —— GATT service / advertising lifecycle ——
    // Advertising used to start immediately after addService, whose result
    // was ignored: a peer could connect and discover before the service
    // existed, get nothing, and wait forever. Advertising now waits for
    // onServiceAdded (bounded retries, then degraded advertising anyway so
    // the phone stays discoverable and the peer's discovery retry can win).
    @Volatile private var serverStarted = false
    @Volatile private var serviceReady = false
    @Volatile private var advertiseWanted = false
    @Volatile private var advertiseStartRequested = false
    private var pendingService: BluetoothGattService? = null
    private var serviceAddAttempts = 0
    private var l2capCharacteristic: BluetoothGattCharacteristic? = null
    /** Peers subscribed to L2CAP-offer notifications, by address. */
    private val offerSubscribers = ConcurrentHashMap<String, BluetoothDevice>()

    // —— Per-peer offer/discovery state (client side) ——
    private val offerAttempts = ConcurrentHashMap<String, Int>()
    private val offerTimerTokens = ConcurrentHashMap<String, Any>()
    private val discoveryStarted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val discoveryAttempts = ConcurrentHashMap<String, Int>()
    private val pendingDescriptorWrites = ConcurrentHashMap<String, ArrayDeque<UUID>>()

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

        // Read + notify: the PSM changes when the L2CAP accept loop
        // re-listens, and existing clients must learn the new one instead
        // of dialling the dead PSM until the BLE link drops.
        val l2capChar = BluetoothGattCharacteristic(
            L2CAP_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        l2capChar.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        l2capCharacteristic = l2capChar

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(pttChar)
        service.addCharacteristic(channelChar)
        service.addCharacteristic(l2capChar)

        gattServer = manager.openGattServer(context, gattServerCallback)
        serverStarted = true
        serviceReady = false
        pendingService = service
        serviceAddAttempts = 0
        if (gattServer == null) {
            Log.e(TAG, "openGattServer returned null — no GATT service to publish")
            // Degraded: advertise anyway rather than stay undiscoverable.
            serviceReady = true
            maybeStartAdvertising()
            return
        }
        addPendingService()
        Log.i(TAG, "GATT server started")
    }

    private fun addPendingService() {
        val server = gattServer ?: return
        val service = pendingService ?: return
        serviceAddAttempts++
        if (!server.addService(service)) {
            Log.w(TAG, "addService refused (attempt $serviceAddAttempts)")
            scheduleServiceAddRetry()
        }
        // Success is confirmed in onServiceAdded, which releases advertising.
    }

    private fun scheduleServiceAddRetry() {
        if (serviceAddAttempts >= SERVICE_ADD_MAX_ATTEMPTS) {
            Log.e(TAG, "GATT service never added — advertising degraded; peers will retry discovery")
            serviceReady = true
            maybeStartAdvertising()
            return
        }
        handler.postDelayed({
            if (!serviceReady) addPendingService()
        }, 500L * serviceAddAttempts)
    }

    /**
     * Our L2CAP PSM changed (listener opened, died, or re-listened on a new
     * channel): push the current offer to every subscribed peer.
     */
    @Suppress("DEPRECATION")
    fun notifyL2capOfferChanged() {
        val server = gattServer ?: return
        val char = l2capCharacteristic ?: return
        if (offerSubscribers.isEmpty()) return
        val value = (localL2capOffer?.invoke() ?: L2capOffer(0, 0L)).encode()
        char.value = value
        for ((address, device) in offerSubscribers) {
            val ok = try {
                server.notifyCharacteristicChanged(device, char, false)
            } catch (e: Exception) {
                Log.w(TAG, "Offer notify to $address failed: ${e.message}")
                false
            }
            Log.d(TAG, "Offer notify to $address (ok=$ok)")
        }
    }

    fun stopServer() {
        gattServer?.close()
        gattServer = null
        serverStarted = false
        serviceReady = false
        pendingService = null
        l2capCharacteristic = null
        offerSubscribers.clear()
        Log.i(TAG, "GATT server stopped")
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "GATT service added — advertising may start")
                serviceReady = true
                maybeStartAdvertising()
            } else {
                Log.w(TAG, "onServiceAdded failed status=$status")
                scheduleServiceAddRetry()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedPeers[device.address] = device

                Log.i(TAG, "BLE peer connected: ${device.name ?: device.address}")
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
                            Log.i(TAG, "\u2190 PTT_START from ${device.name ?: device.address}")
                            listener?.onPttStartReceived(device.address)
                        }
                        CMD_PTT_STOP -> {
                            Log.i(TAG, "\u2190 PTT_STOP from ${device.name ?: device.address}")
                            listener?.onPttStopReceived(device.address)
                        }
                        CMD_READY_ACK -> {
                            Log.i(TAG, "\u2190 READY_ACK from ${device.name ?: device.address}")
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
                Log.d(TAG, "CCCD write from ${device.name ?: device.address}")
                if (descriptor.characteristic?.uuid == L2CAP_CHAR_UUID) {
                    val enabled = value != null &&
                        value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    if (enabled) {
                        offerSubscribers[device.address] = device
                    } else {
                        offerSubscribers.remove(device.address)
                    }
                }
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }
    }

    // —— BLE Advertising (makes us discoverable) ——

    fun startAdvertising() {
        advertiseWanted = true
        maybeStartAdvertising()
    }

    private fun maybeStartAdvertising() {
        if (!advertiseWanted || advertiseStartRequested) return
        if (serverStarted && !serviceReady) {
            Log.i(TAG, "Advertising deferred until GATT service is added")
            return
        }
        advertiseStartRequested = true
        startAdvertisingNow()
    }

    private fun startAdvertisingNow() {
        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.w(TAG, "BLE advertising not supported on this device")
            advertiseStartRequested = false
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

        advertiser?.startAdvertising(settings, data, advertiseCallback)
        Log.i(TAG, "BLE advertising requested")
    }

    fun stopAdvertising() {
        advertiseWanted = false
        advertiseStartRequested = false
        if (advertising.getAndSet(false)) {
            advertiser?.stopAdvertising(advertiseCallback)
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
            advertiseStartRequested = false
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

        scanner?.startScan(listOf(filter), settings, scanCallback)
        scanning.set(true)
        Log.i(TAG, "BLE scanning started")
    }

    fun stopScanning() {
        if (scanning.getAndSet(false)) {
            scanner?.stopScan(scanCallback)
            Log.i(TAG, "BLE scanning stopped")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            if (!connectedPeers.containsKey(device.address)) {
                Log.i(TAG, "Discovered SassyTalkie peer: ${device.name ?: device.address}")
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
        char.value = bytes
        val success = gatt.writeCharacteristic(char)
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
            char.value = byteArrayOf(cmd)
            val success = gatt.writeCharacteristic(char)
            Log.d(TAG, "\u2192 $label to $address (success=$success)")
        }
    }


    // —— Offer read / discovery lifecycle (client side) ——

    /** Discover services once per connection; retries re-arm explicitly. */
    private fun requestDiscovery(device: BluetoothDevice, gatt: BluetoothGatt) {
        if (peerGattClients[device.address] !== gatt) return
        if (!discoveryStarted.add(device.address)) return
        if (!gatt.discoverServices()) {
            Log.w(TAG, "discoverServices refused for ${device.address}")
            scheduleDiscoveryRetry(device, gatt)
        }
    }

    private fun scheduleDiscoveryRetry(device: BluetoothDevice, gatt: BluetoothGatt) {
        val attempt = (discoveryAttempts[device.address] ?: 0) + 1
        discoveryAttempts[device.address] = attempt
        if (attempt > DISCOVERY_MAX_ATTEMPTS) {
            Log.w(TAG, "Service discovery never succeeded for ${device.address}")
            discoveryStarted.remove(device.address)
            l2capUnavailableCallback?.invoke(device)
            return
        }
        // The service may simply not be added on the peer yet (its
        // advertising raced its addService); rediscover instead of waiting
        // forever on a connected-but-useless link.
        handler.postDelayed({
            discoveryStarted.remove(device.address)
            requestDiscovery(device, gatt)
        }, 500L shl (attempt - 1).coerceAtMost(3))
    }

    private fun scheduleOfferReread(device: BluetoothDevice, gatt: BluetoothGatt, delayMs: Long) {
        val token = offerTimerTokens.getOrPut(device.address) { Any() }
        handler.removeCallbacksAndMessages(token)
        handler.postAtTime(
            { readL2capOffer(device, gatt, 0) },
            token,
            android.os.SystemClock.uptimeMillis() + delayMs
        )
    }

    /**
     * One completed offer read (or a definitive missing characteristic).
     * Transient outcomes retry with bounded backoff instead of marking the
     * peer L2CAP-unsupported until link loss; after fallback a slow
     * periodic re-read still picks up a late or changed PSM.
     */
    private fun handleOfferOutcome(
        device: BluetoothDevice, gatt: BluetoothGatt,
        outcome: OfferRetryPolicy.Outcome, offer: L2capOffer?
    ) {
        if (outcome == OfferRetryPolicy.Outcome.DIALABLE && offer != null) {
            offerAttempts.remove(device.address)
            l2capOfferCallback?.invoke(device, offer.psm, offer.nonce)
            // Notify should report PSM changes; the slow re-read covers a
            // failed subscription or a peer too old to notify.
            scheduleOfferReread(device, gatt, OfferRetryPolicy.PERIODIC_REREAD_MS)
            return
        }
        val attempt = (offerAttempts[device.address] ?: 0) + 1
        offerAttempts[device.address] = attempt
        val delay = OfferRetryPolicy.retryDelayMs(outcome, attempt)
        if (delay != null) {
            Log.i(TAG, "No usable L2CAP offer from ${device.address} yet ($outcome, attempt $attempt) — re-reading in ${delay}ms")
            scheduleOfferReread(device, gatt, delay)
        } else {
            Log.i(TAG, "No usable L2CAP offer from ${device.address} ($outcome) — falling back, periodic re-read continues")
            l2capUnavailableCallback?.invoke(device)
            if (outcome != OfferRetryPolicy.Outcome.NO_CHARACTERISTIC) {
                scheduleOfferReread(device, gatt, OfferRetryPolicy.PERIODIC_REREAD_MS)
            }
        }
    }

    /**
     * Ask the peer which L2CAP channel carries its audio. A control write
     * (heartbeat) may be in flight, in which case the stack refuses the
     * read; retry briefly rather than lose the audio link. A completed
     * read with psm=0/error is handled by [handleOfferOutcome].
     */
    private fun readL2capOffer(device: BluetoothDevice, gatt: BluetoothGatt, attempt: Int) {
        if (peerGattClients[device.address] !== gatt) return // link went away
        val char = gatt.getService(SERVICE_UUID)?.getCharacteristic(L2CAP_CHAR_UUID)
        if (char == null) {
            // Service table is complete once discovered: no characteristic
            // means an older build, definitively.
            handleOfferOutcome(device, gatt, OfferRetryPolicy.Outcome.NO_CHARACTERISTIC, null)
            return
        }
        if (gatt.readCharacteristic(char)) return
        if (attempt >= OFFER_READ_MAX_ATTEMPTS) {
            Log.w(TAG, "L2CAP offer read never accepted for ${device.address}")
            handleOfferOutcome(device, gatt, OfferRetryPolicy.Outcome.READ_ERROR, null)
            return
        }
        handler.postDelayed({ readL2capOffer(device, gatt, attempt + 1) }, OFFER_READ_RETRY_MS)
    }

    /** Write queued CCCD descriptors one at a time, then read the offer. */
    private fun writeNextDescriptor(device: BluetoothDevice, gatt: BluetoothGatt) {
        val queue = pendingDescriptorWrites[device.address]
        val charUuid = queue?.firstOrNull()
        if (charUuid == null) {
            readL2capOffer(device, gatt, 0)
            return
        }
        val desc = gatt.getService(SERVICE_UUID)
            ?.getCharacteristic(charUuid)?.getDescriptor(CCCD_UUID)
        if (desc == null) {
            queue.removeFirst()
            writeNextDescriptor(device, gatt)
            return
        }
        @Suppress("DEPRECATION")
        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION")
        if (!gatt.writeDescriptor(desc)) {
            // Busy stack: drop this subscription (periodic offer re-read
            // still covers PSM changes) and move on rather than stall.
            Log.w(TAG, "CCCD write refused for $charUuid on ${device.address}")
            queue.removeFirst()
            writeNextDescriptor(device, gatt)
        }
    }

    // —— Connect to a discovered peer's GATT server ——

    fun connectToPeer(device: BluetoothDevice) {
        if (peerGattClients.containsKey(device.address)) return
        // Claim the in-flight slot atomically; if another scan result already
        // started a connect to this address, bail out instead of racing a 2nd connectGatt.
        if (!connectingPeers.add(device.address)) return

        Log.i(TAG, "Connecting GATT client to ${device.name ?: device.address}")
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
                        requestDiscovery(device, gatt)
                    } else {
                        // Some OEM stacks accept requestMtu and never call
                        // onMtuChanged. Discover anyway after a timeout;
                        // requestDiscovery is once-only, so a late MTU
                        // callback cannot double-discover.
                        handler.postDelayed({
                            if (peerGattClients[device.address] === gatt &&
                                !discoveryStarted.contains(device.address)
                            ) {
                                Log.w(TAG, "onMtuChanged never fired for ${device.address} — discovering at current MTU")
                                requestDiscovery(device, gatt)
                            }
                        }, MTU_CALLBACK_TIMEOUT_MS)
                    }

                    Log.i(TAG, "GATT client connected to ${device.name ?: device.address}")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val wasLinked = peerGattClients.remove(device.address) != null
                    connectedPeers.remove(device.address)
                    connectingPeers.remove(device.address)
                    offerAttempts.remove(device.address)
                    discoveryStarted.remove(device.address)
                    discoveryAttempts.remove(device.address)
                    pendingDescriptorWrites.remove(device.address)
                    offerTimerTokens.remove(device.address)?.let {
                        handler.removeCallbacksAndMessages(it)
                    }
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
                requestDiscovery(device, gatt)
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val svc = if (status == BluetoothGatt.GATT_SUCCESS) {
                    gatt.getService(SERVICE_UUID)
                } else null
                if (svc == null) {
                    // Peer advertised before its service was added, or the
                    // discovery itself failed: retry bounded instead of
                    // sitting connected with no offer and no fallback.
                    Log.w(TAG, "Service discovery for ${device.address}: status=$status svc=${svc != null} — retrying")
                    scheduleDiscoveryRetry(device, gatt)
                    return
                }
                discoveryAttempts.remove(device.address)
                Log.i(TAG, "BLE signaling channel ready with ${device.name ?: device.address}")
                // Subscribe to PTT notifications and L2CAP-offer
                // notifications (PSM changes), one CCCD write at a time;
                // writeNextDescriptor reads the offer when the queue drains.
                val queue = ArrayDeque<UUID>()
                for (uuid in listOf(PTT_CHAR_UUID, L2CAP_CHAR_UUID)) {
                    val char = svc.getCharacteristic(uuid)
                    if (char != null && char.getDescriptor(CCCD_UUID) != null) {
                        gatt.setCharacteristicNotification(char, true)
                        queue.addLast(uuid)
                    }
                }
                pendingDescriptorWrites[device.address] = queue
                writeNextDescriptor(device, gatt)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid == CCCD_UUID) {
                    pendingDescriptorWrites[device.address]?.removeFirstOrNull()
                    writeNextDescriptor(device, gatt)
                }
            }

            @Deprecated("Deprecated in API 33; the framework still routes here")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
            ) {
                if (characteristic.uuid != L2CAP_CHAR_UUID) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    handleOfferOutcome(device, gatt, OfferRetryPolicy.Outcome.READ_ERROR, null)
                    return
                }
                val offer = L2capOffer.decode(characteristic.value)
                if (offer != null && offer.dialable) {
                    handleOfferOutcome(device, gatt, OfferRetryPolicy.Outcome.DIALABLE, offer)
                } else {
                    // psm=0: peer published before its listener was up, or
                    // it cannot listen (old Android). Transient until the
                    // bounded retries say otherwise.
                    handleOfferOutcome(device, gatt, OfferRetryPolicy.Outcome.NOT_LISTENING_YET, null)
                }
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (characteristic.uuid == L2CAP_CHAR_UUID) {
                    // Peer re-listened on a new PSM (or stopped listening).
                    val offer = L2capOffer.decode(characteristic.value)
                    if (offer != null && offer.dialable) {
                        handleOfferOutcome(device, gatt, OfferRetryPolicy.Outcome.DIALABLE, offer)
                    } else {
                        handleOfferOutcome(device, gatt, OfferRetryPolicy.Outcome.NOT_LISTENING_YET, null)
                    }
                    return
                }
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
        val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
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
        offerAttempts.clear()
        offerTimerTokens.clear()
        discoveryStarted.clear()
        discoveryAttempts.clear()
        pendingDescriptorWrites.clear()
        stopServer()
    }
}
