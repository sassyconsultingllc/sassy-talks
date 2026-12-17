// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-JJ5MRTFW76ZR
package com.sassyconsulting.sassytalkie.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.sassyconsulting.sassytalkie.AudioFrameV2
import com.sassyconsulting.sassytalkie.AuthenticatedControlPlane
import com.sassyconsulting.sassytalkie.BtPeerAdmission
import com.sassyconsulting.sassytalkie.BtPeerLiveness
import com.sassyconsulting.sassytalkie.BtTxQueue
import com.sassyconsulting.sassytalkie.ControlFrame
import com.sassyconsulting.sassytalkie.InstallId
import com.sassyconsulting.sassytalkie.PendingPeerAuth
import com.sassyconsulting.sassytalkie.PresenceState
import com.sassyconsulting.sassytalkie.TxPumpGeneration
import com.sassyconsulting.sassytalkie.SassyTalkNative
import com.sassyconsulting.sassytalkie.safeName
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bluetooth RFCOMM transport for SassyTalkie PTT audio.
 *
 * Manages peer-to-peer RFCOMM connections with:
 * - Triple fallback for connection (standard → insecure → reflection port 1)
 * - Connection state gating on PTT (won't start mic if no peers)
 * - Channel sync on peer connect
 * - Robust RX frame reassembly (length-prefixed framing)
 * - Proper dead peer cleanup
 *
 * Data flow:
 *   TX: Rust mic → btEncodeFrame() → this class writes to RFCOMM sockets
 *   RX: RFCOMM socket → this class reads → btDecodeFrame() → Rust plays audio
 */
@SuppressLint("MissingPermission")
class BluetoothTransport(private val context: Context) {

    companion object {
        private const val TAG = "BluetoothTransport"

        // Standard SPP UUID for walkie-talkie audio
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        // Service name for server socket
        private const val SERVICE_NAME = "SassyTalkBT"

        // Frame protocol: [length:4 LE][payload:N]
        private const val FRAME_HEADER_SIZE = 4
        private const val MAX_FRAME_SIZE = 4096

        // Channel-sync control message framing. A plain [0xFF,0xFF,channel]
        // 3-byte payload collides with any legitimate 3-byte audio/control
        // frame whose first two bytes happen to be 0xFF. Use a reserved 3-byte
        // magic (0xFF 0xFF 0x53 = 'S') plus a dedicated type byte 0x01, so the
        // sync message is a fixed 5-byte payload that audio frames cannot match.
        // Layout: [0xFF][0xFF][0x53][0x01][channel].
        private val CHANNEL_SYNC_MAGIC = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x53.toByte())
        private const val CHANNEL_SYNC_TYPE: Byte = 0x01
        private const val CHANNEL_SYNC_LEN = 5

        // Peer-authentication frames, same reserved magic, own type bytes:
        //   challenge: [magic:3][0x02][nonce:8 LE]            (12-byte payload)
        //   hello:     [magic:3][0x03][sealed envelope bytes] (variable)
        // The hello is an OP_HEARTBEAT control frame sealed with the
        // existing AuthenticatedControlPlane room-key envelope, with the
        // challenge nonce carried in the heartbeat epoch field so the
        // proof is bound to this socket and cannot be replayed onto
        // another one. No new crypto, no new opcode.
        private const val AUTH_CHALLENGE_TYPE: Byte = 0x02
        private const val AUTH_HELLO_TYPE: Byte = 0x03
        private const val AUTH_CHALLENGE_LEN = 12

        // A socket that proves nothing within this window is closed.
        // Generous vs the sub-second happy path so a session key that is
        // still loading at connect time can arrive; challenges re-send
        // every AUTH_RETRY_MS meanwhile.
        private const val PENDING_AUTH_TIMEOUT_MS = 10_000L
        private const val AUTH_RETRY_MS = 2_000L

        // Bound unauthenticated sockets so a nearby device cannot exhaust
        // threads/file descriptors by opening channels it never proves.
        private const val MAX_PENDING_PEERS = 8

        // Dead peer detection timeout (ms)
        private const val DEAD_PEER_TIMEOUT_MS = 10_000L
        private const val KEEPALIVE_INTERVAL_MS = 3_000L

        // How long the non-dialing side waits for the peer's inbound L2CAP
        // channel before dialing itself.
        private const val L2CAP_PASSIVE_WAIT_MS = 6_000L

        // Per-peer TX queue bound. At ~50 audio frames/sec, 32 frames is
        // ~640 ms of audio — more than the age limit below, so the age
        // limit is what normally bites; the capacity is the hard bound
        // that keeps a non-reading peer from growing memory without limit.
        private const val TX_QUEUE_CAPACITY = 32

        // Audio older than this when the writer reaches it is dropped, not
        // written: on a reliable stream, backpressure loss must become a
        // gap, not seconds of stale speech arriving late.
        private const val TX_AUDIO_MAX_AGE_MS = 500L

        // Probe / channel-sync frames get a longer leash than audio but
        // still expire: a probe echo written seconds late would report a
        // bogus RTT, and a stale keepalive proves nothing.
        private const val TX_CONTROL_MAX_AGE_MS = 1_000L
    }

    // ── State ──

    enum class State { DISCONNECTED, CONNECTING, CONNECTED }

    @Volatile
    var state: State = State.DISCONNECTED
        private set

    // Single lock guarding all `state` transitions. Transitions are compound
    // (they depend on whether `connectedPeers` is empty) so plain @Volatile
    // visibility is not enough — concurrent connect/disconnect paths could
    // otherwise clobber each other (e.g. report CONNECTED with no peers, or a
    // racing failed-connect overwriting a successful one). All writes to
    // `state` must go through the helpers below.
    private val stateLock = Any()

    /**
     * Recompute `state` from the authoritative source of truth (`connectedPeers`).
     * CONNECTED iff at least one peer is present, otherwise DISCONNECTED. Never
     * downgrades or fabricates CONNECTING. Safe to call from any thread.
     */
    private fun refreshState() {
        synchronized(stateLock) {
            state = if (connectedPeers.isEmpty()) State.DISCONNECTED else State.CONNECTED
        }
    }

    /**
     * Mark CONNECTING only while genuinely idle (no peers yet). If peers already
     * exist we keep CONNECTED rather than regressing to CONNECTING — a new
     * connect attempt must not visually disconnect existing peers.
     */
    private fun markConnecting() {
        synchronized(stateLock) {
            if (connectedPeers.isEmpty()) {
                state = State.CONNECTING
            }
        }
    }

    /** Force DISCONNECTED (used by shutdown, which tears down all peers). */
    private fun forceDisconnected() {
        synchronized(stateLock) {
            state = State.DISCONNECTED
        }
    }

    private val btAdapter: BluetoothAdapter? by lazy {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter
    }

    // ── Connected Peers ──

    data class ConnectedPeer(
        val device: BluetoothDevice,
        val socket: BluetoothSocket,
        val input: InputStream,
        val output: OutputStream
    ) {
        // RX-only liveness. Deliberately NOT updated by local writes: a
        // successful write into the local socket buffer is not evidence
        // the peer exists (half-open links buffer keepalives happily),
        // and stamping it here is what made dead peers immortal. Only a
        // frame arriving from the peer — audio, probe echo, or its
        // channel-sync keepalive — moves the deadline.
        val liveness = BtPeerLiveness(System.currentTimeMillis())

        // Bounded outbound queue drained by this peer's own writer thread.
        // The TX pump only enqueues; it never writes to a socket directly,
        // so one slow/dead/hostile peer cannot block the pump or starve
        // the other peers (head-of-line blocking). Auth frames ride the
        // same queue (writer starts while the socket is still pending).
        val txQueue = BtTxQueue(TX_QUEUE_CAPACITY)

        // Authentication state for this socket. Starts PENDING; only a
        // challenge-bound sealed hello promotes it into connectedPeers.
        val auth = PendingPeerAuth(
            challengeNonce = java.security.SecureRandom().nextLong(),
            deadlineMs = System.currentTimeMillis() + PENDING_AUTH_TIMEOUT_MS,
        )

        @Volatile var closed: Boolean = false
        @Volatile var lastChallengeSentMs: Long = 0L
    }

    // Authenticated peers ONLY. Everything that counts a peer — peerCount,
    // isConnected, state, TX pump, sendRaw, dead-peer monitor, and through
    // connectedPeerCount PttCoordinator's canTransmit — reads this map, so
    // an unauthenticated socket satisfies none of them.
    private val connectedPeers = ConcurrentHashMap<String, ConnectedPeer>()

    // Sockets still proving room membership. They get an RX thread (to
    // receive the hello) and challenges, nothing else: no TX audio, no
    // channel-sync, no decode/echo of their frames, no peer count.
    private val pendingPeers = ConcurrentHashMap<String, ConnectedPeer>()
    private val authSweeperRunning = AtomicBoolean(false)
    // Transport lifecycle flag: gates the per-peer RX threads and the
    // dead-peer monitor. True from startAcceptThread() until shutdown().
    // Deliberately NOT tied to accept-loop health — a failed server socket
    // must not kill RX for outbound-connected peers.
    private val running = AtomicBoolean(false)
    // Accept-loop guard: true only while the bt-accept thread is alive, so a
    // later startAcceptThread() can restart it after a failure. Previously
    // `running` doubled as this guard, and an accept-loop exit with `running`
    // still true made startAcceptThread a permanent no-op.
    private val acceptLoopActive = AtomicBoolean(false)
    private val txPumpRunning = AtomicBoolean(false)

    // Generation guard for the TX pump: stopTxPump()/startTxPump()
    // invalidate every earlier pump, so a pump that was blocked (e.g. in
    // btEncodeFrame) across a release + re-press exits instead of looping
    // alongside its replacement and reordering frames.
    private val txPumpGeneration = TxPumpGeneration()
    private val peerCount = AtomicInteger(0)

    // TX epoch/seq bookkeeping for the PTT_STOP_V2 → EOT_ACK "Delivered" tick.
    // The wire audio payload is encrypted (AES-GCM ciphertext) so we can't
    // recover seq by decoding the frame on the way out. Track it locally
    // instead — the seq only has to be monotonic and echoed by the receiver.
    @Volatile private var txEpoch: Long = 0L
    private val txSeqCounter = AtomicInteger(0)

    // Server socket for incoming connections
    private var serverSocket: BluetoothServerSocket? = null

    // ── BLE L2CAP channel (Android 10+) ──
    //
    // Classic RFCOMM can only reach a phone whose real hardware address we
    // know, and Android hides that until the two phones are paired. A BLE
    // scan hands us the peer's rotating private address instead, which a
    // classic dial can never reach. An LE connection-oriented channel rides
    // the BLE link that already exists, needs no pairing and no prompt, and
    // gives the same BluetoothSocket byte stream, so everything above the
    // socket (framing, keepalive, TX pump, RX thread) is unchanged.

    private var l2capServer: BluetoothServerSocket? = null
    private val l2capAcceptActive = AtomicBoolean(false)

    /** PSM peers must dial to reach us, or 0 while not listening. */
    @Volatile var l2capPsm: Int = 0
        private set

    /** Random per process; only used to decide which side dials. */
    val linkNonce: Long = java.security.SecureRandom().nextLong()

    /**
     * Invoked whenever [l2capPsm] changes (listener opened, died, or
     * re-listened on a new channel) so the GATT offer can be re-published
     * to subscribed peers instead of leaving them dialling a stale PSM.
     */
    @Volatile var onL2capPsmChanged: ((Int) -> Unit)? = null

    private fun publishPsm(psm: Int) {
        if (l2capPsm == psm) return
        l2capPsm = psm
        try { onL2capPsmChanged?.invoke(psm) } catch (e: Exception) {
            Log.w(TAG, "onL2capPsmChanged callback failed: ${e.message}")
        }
    }

    private class PeerOffer(val psm: Int, val weDial: Boolean, val atMs: Long)

    /** address -> the L2CAP offer read from that peer over GATT. */
    private val l2capOffers = ConcurrentHashMap<String, PeerOffer>()
    /** Peers that publish no L2CAP offer (older app builds): classic RFCOMM only. */
    private val l2capUnsupported: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val l2capSupported: Boolean
        get() = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q

    /** The peer told us (over GATT) which L2CAP channel it listens on. */
    fun onL2capOffer(device: BluetoothDevice, psm: Int, peerNonce: Long) {
        if (!l2capSupported) return
        val weDial = com.sassyconsulting.sassytalkie.L2capOffer.localDials(linkNonce, peerNonce)
        // Keep the original timestamp when the same offer is re-read
        // periodically: planDial's passive-wait clock must not restart on
        // every re-read, or the passive side would never dial itself.
        val existing = l2capOffers[device.address]
        val atMs = if (existing != null && existing.psm == psm) {
            existing.atMs
        } else {
            android.os.SystemClock.elapsedRealtime()
        }
        l2capOffers[device.address] = PeerOffer(psm, weDial, atMs)
        l2capUnsupported.remove(device.address)
        Log.i(TAG, "L2CAP offer from ${device.address}: psm=$psm weDial=$weDial")
        connectDevice(device)
    }

    /** The peer has no L2CAP offer to give: fall back to classic RFCOMM. */
    fun onL2capUnavailable(device: BluetoothDevice) {
        l2capOffers.remove(device.address)
        if (l2capUnsupported.add(device.address)) {
            Log.i(TAG, "No L2CAP offer from ${device.address} — classic RFCOMM only")
        }
        connectDevice(device)
    }

    /** Forget per-link state when the BLE link to [address] goes away. */
    fun onBleLinkLost(address: String) {
        l2capOffers.remove(address)
        l2capUnsupported.remove(address)
        rfcommFailures.remove(address)
    }

    // ── Public API ──

    val isConnected: Boolean get() = connectedPeers.isNotEmpty()
    val connectedPeerCount: Int get() = peerCount.get()
    val peerNames: List<String> get() = connectedPeers.values.map { it.device.safeName() }

    /**
     * Optional callback invoked whenever a V2 audio frame is received.
     * Called on the RX thread with (peerId, epoch, seq).
     * Used by PttCoordinator to track lastRxEpoch/lastRxSeq for RECV_ACK.
     */
    var audioFrameCallback: ((peerId: String, epoch: Long, seq: Int) -> Unit)? = null

    /**
     * Optional callback invoked whenever a V2 audio frame is received, with full decoded frame.
     * Called on the RX thread with (peerId, decoded).
     * Used by PttCoordinator for probe detection (Task 7.1).
     */
    var audioFrameV2Callback: ((peerId: String, decoded: com.sassyconsulting.sassytalkie.AudioV2Decoded) -> Unit)? = null

    /**
     * Optional callback invoked whenever a V2 audio frame is successfully transmitted.
     * Called on the TX pump thread with (epoch, seq).
     * Used by PttCoordinator to track lastTxSeq for PTT_STOP_V2 / EOT_ACK.
     */
    var txFrameCallback: ((epoch: Long, seq: Int) -> Unit)? = null

    /**
     * Set the session epoch used when reporting outbound audio frames via
     * [txFrameCallback]. Called by PttCoordinator with its selfEpoch so the
     * receiver's EOT_ACK (echoing our epoch+seq) can be matched on our side.
     * Resets the seq counter — subsequent TX frames start at seq 0.
     */
    fun setTxEpoch(epoch: Long) {
        txEpoch = epoch
        txSeqCounter.set(0)
    }

    /**
     * True if a socket to [address] exists, authenticated or still
     * proving itself. This is dial suppression for the retry loops (do
     * not open a second socket while one is authenticating), NOT a
     * liveness/canTransmit signal — that is [connectedPeerCount], which
     * counts authenticated peers only.
     */
    fun isConnectedTo(address: String): Boolean =
        connectedPeers.containsKey(address) || pendingPeers.containsKey(address)

    /** Connect RFCOMM to a device (auto-connect from BLE peer discovery) */
    fun connectDevice(device: BluetoothDevice) {
        // One dial per device at a time. Every BLE scan result and the 3 s
        // retry loop land here; unguarded, a dozen threads each ran three
        // blocking connects to the same address and starved each other.
        if (isConnectedTo(device.address)) return
        val retryAt = rfcommFailures[device.address]?.second ?: 0L
        if (android.os.SystemClock.elapsedRealtime() < retryAt) return
        // Decide before spawning anything: this is called for every BLE peer
        // every few seconds, and most calls have nothing to do.
        val plan = planDial(device) ?: return
        if (!dialing.add(device.address)) return
        Thread {
            Thread.currentThread().name = "bt-connect-${device.address.takeLast(5)}"
            try {
                when (plan) {
                    is DialPlan.L2cap -> {
                        val bonded = try { device.bondState == BluetoothDevice.BOND_BONDED } catch (_: Exception) { false }
                        // Repeated L2CAP failure with a bonded peer: classic can still work.
                        if (!connectL2cap(device, plan.psm) && bonded &&
                            (rfcommFailures[device.address]?.first ?: 0) >= 3
                        ) connectTo(device)
                    }
                    DialPlan.Rfcomm -> connectTo(device)
                }
            } finally {
                dialing.remove(device.address)
            }
        }.start()
    }

    private sealed class DialPlan {
        class L2cap(val psm: Int) : DialPlan()
        object Rfcomm : DialPlan()
    }

    /** Which link to open to [device] right now, or null to wait. */
    private fun planDial(device: BluetoothDevice): DialPlan? {
        val addr = device.address
        if (!l2capSupported) return DialPlan.Rfcomm
        val offer = l2capOffers[addr]
        if (offer != null) {
            if (offer.weDial) return DialPlan.L2cap(offer.psm)
            // The peer is the designated dialer. Dial ourselves only if its
            // channel has not arrived AND we have no audio link at all. The
            // second condition matters because a phone can appear under two
            // BLE addresses (one it advertises on, one it connects from): its
            // inbound channel is then filed under the other address, and
            // dialing here would open a second channel to the same phone.
            val waitedMs = android.os.SystemClock.elapsedRealtime() - offer.atMs
            return if (waitedMs >= L2CAP_PASSIVE_WAIT_MS && connectedPeers.isEmpty()) {
                DialPlan.L2cap(offer.psm)
            } else {
                null
            }
        }
        val bonded = try { device.bondState == BluetoothDevice.BOND_BONDED } catch (_: Exception) { false }
        if (bonded || addr in l2capUnsupported) return DialPlan.Rfcomm
        // Unpaired, and no offer read yet: a classic page to a BLE address
        // cannot succeed and only jams the radio. Wait for the GATT read.
        return null
    }

    @android.annotation.TargetApi(android.os.Build.VERSION_CODES.Q)
    private fun connectL2cap(device: BluetoothDevice, psm: Int): Boolean {
        val addr = device.address
        if (connectedPeers.containsKey(addr)) return true
        markConnecting()
        var attempt: BluetoothSocket? = null
        try {
            // "Insecure" = no Bluetooth-level pairing. Every audio frame is
            // already AES-GCM sealed with the room key before it gets here.
            val socket = device.createInsecureL2capChannel(psm)
            attempt = socket
            socket.connect()
            onPeerConnected(device, socket)
            rfcommFailures.remove(addr)
            Log.i(TAG, "L2CAP connected to $addr (psm=$psm, maxTx=${socket.maxTransmitPacketSize})")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "L2CAP connect to $addr psm=$psm failed: ${e.message}")
            try { attempt?.close() } catch (_: IOException) {}
        }
        val failures = (rfcommFailures[addr]?.first ?: 0) + 1
        val waitMs = (2_000L shl (failures - 1).coerceAtMost(4)).coerceAtMost(30_000L)
        rfcommFailures[addr] = failures to (android.os.SystemClock.elapsedRealtime() + waitMs)
        refreshState()
        return false
    }

    /** Listen for inbound L2CAP channels. No-op below Android 10. */
    private fun startL2capAcceptThread() {
        if (!l2capSupported) return
        if (l2capAcceptActive.getAndSet(true)) return
        // Open the listener synchronously, before the caller starts GATT
        // advertising: a fast peer must never read psm=0 ("not listening")
        // from a phone that is about to listen. If this fails, the accept
        // thread below retries on its existing cadence and publishes the
        // PSM when it succeeds.
        if (l2capServer == null) {
            l2capServer = try {
                openL2capServer()
            } catch (e: Exception) {
                Log.e(TAG, "L2CAP listen failed at startup: ${e.message}")
                null
            }
        }
        Thread {
            Thread.currentThread().name = "bt-l2cap-accept"
            try {
                while (running.get()) {
                    if (l2capServer == null) {
                        l2capServer = try {
                            openL2capServer()
                        } catch (e: Exception) {
                            Log.e(TAG, "L2CAP listen failed: ${e.message}")
                            null
                        }
                        if (l2capServer == null) {
                            publishPsm(0)
                            Thread.sleep(5_000)
                            continue
                        }
                    }
                    val startNs = System.nanoTime()
                    try {
                        val socket = l2capServer?.accept(30_000) ?: continue
                        val device = socket.remoteDevice
                        Log.i(TAG, "Accepted L2CAP channel from ${device.address}")
                        onPeerConnected(device, socket)
                    } catch (e: SecurityException) {
                        if (!running.get()) break
                        Log.w(TAG, "L2CAP accept blocked, Bluetooth permission revoked: ${e.message}")
                        try { l2capServer?.close() } catch (_: IOException) {}
                        l2capServer = null
                        publishPsm(0)
                        Thread.sleep(5_000)
                    } catch (e: IOException) {
                        if (!running.get()) break
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                        if (elapsedMs < 5_000) {
                            // Returned far sooner than the timeout: the server
                            // socket is dead. Re-listen (the PSM will change;
                            // subscribed peers are notified via publishPsm).
                            Log.w(TAG, "L2CAP accept error (${elapsedMs}ms): ${e.message} — re-listening")
                            try { l2capServer?.close() } catch (_: IOException) {}
                            l2capServer = null
                            publishPsm(0)
                            Thread.sleep(1_000)
                        }
                    }
                }
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                l2capAcceptActive.set(false)
            }
        }.start()
    }

    @android.annotation.TargetApi(android.os.Build.VERSION_CODES.Q)
    private fun openL2capServer(): BluetoothServerSocket? {
        val server = btAdapter?.listenUsingInsecureL2capChannel() ?: return null
        publishPsm(server.psm)
        Log.i(TAG, "L2CAP listening on psm=${server.psm}")
        return server
    }

    private val dialing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** address -> (consecutive failed dials, elapsedRealtime before which we do not redial). */
    private val rfcommFailures = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()

    /**
     * Connect to a remote device using RFCOMM triple fallback.
     * Returns true if connection succeeded.
     */
    fun connectTo(device: BluetoothDevice): Boolean {
        val addr = device.address
        if (connectedPeers.containsKey(addr)) {
            Log.w(TAG, "Already connected to ${device.safeName()}")
            return true
        }

        markConnecting()
        Log.i(TAG, "Connecting to ${device.safeName()} ($addr)...")

        // The app encrypts every frame end to end with the QR-paired room key,
        // so the link does not need Bluetooth-level pairing. Dial the INSECURE
        // (unauthenticated) socket first: it is the only kind that can connect
        // two phones that have never been paired, and it never raises the
        // system pairing dialog. The authenticated socket is tried only for a
        // device that is already bonded.
        val bonded = try { device.bondState == BluetoothDevice.BOND_BONDED } catch (_: Exception) { false }

        var attempt: BluetoothSocket? = null
        try {
            val socket = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            attempt = socket
            socket.connect()
            onPeerConnected(device, socket)
            rfcommFailures.remove(addr)
            Log.i(TAG, "RFCOMM connected (insecure) to ${device.safeName()}")
            return true
        } catch (e: SecurityException) {
            // Permission revoked mid-session: degrade to IP-only, do not
            // try the other socket (it needs the same permission) and do
            // not let this escape the connect thread.
            Log.w(TAG, "RFCOMM (insecure) blocked, Bluetooth permission revoked: ${e.message}")
            try { attempt?.close() } catch (_: IOException) {}
            rfcommFailures[addr] = 1 to (android.os.SystemClock.elapsedRealtime() + 30_000L)
            refreshState()
            return false
        } catch (e: IOException) {
            Log.w(TAG, "Insecure RFCOMM failed for ${device.safeName()}: ${e.message}")
            try { attempt?.close() } catch (_: IOException) {}
        }

        if (bonded) {
            attempt = null
            try {
                val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                attempt = socket
                socket.connect()
                onPeerConnected(device, socket)
                rfcommFailures.remove(addr)
                Log.i(TAG, "RFCOMM connected (bonded) to ${device.safeName()}")
                return true
            } catch (e: SecurityException) {
                // Permission revoked mid-session: degrade to IP-only, do not
                // try the other socket (it needs the same permission) and do
                // not let this escape the connect thread.
                Log.w(TAG, "RFCOMM (bonded) blocked, Bluetooth permission revoked: ${e.message}")
                try { attempt?.close() } catch (_: IOException) {}
                rfcommFailures[addr] = 1 to (android.os.SystemClock.elapsedRealtime() + 30_000L)
                refreshState()
                return false
            } catch (e: IOException) {
                Log.w(TAG, "Bonded RFCOMM failed for ${device.safeName()}: ${e.message}")
                try { attempt?.close() } catch (_: IOException) {}
            }
        }

        // Each failed dial is a multi-second classic page that monopolises the
        // radio the BLE control link shares. Back off per address instead of
        // re-paging on every scan result and every 3 s retry tick.
        val failures = (rfcommFailures[addr]?.first ?: 0) + 1
        val waitMs = (5_000L shl (failures - 1).coerceAtMost(4)).coerceAtMost(60_000L)
        rfcommFailures[addr] = failures to (android.os.SystemClock.elapsedRealtime() + waitMs)
        Log.w(TAG, "RFCOMM unreachable for $addr (attempt $failures) — next dial in ${waitMs / 1000}s")

        refreshState()
        return false
    }

    /**
     * Start accepting incoming RFCOMM connections.
     */
    fun startAcceptThread() {
        running.set(true)
        startL2capAcceptThread()
        if (acceptLoopActive.getAndSet(true)) return

        Thread {
            Thread.currentThread().name = "bt-accept"
            Log.i(TAG, "Accept thread started")

            try {
                while (running.get()) {
                    // (Re)create the server socket whenever we don't have one —
                    // covers first entry, a dead/closed socket after an error,
                    // and an adapter that was off at startup but is on now.
                    if (serverSocket == null) {
                        serverSocket = try {
                            // Insecure listener: accepts both unpaired and
                            // bonded peers, never prompts. Confidentiality is
                            // the app's own AES-GCM layer, not the link's.
                            btAdapter?.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
                        } catch (e: SecurityException) {
                            Log.w(TAG, "RFCOMM listen blocked, Bluetooth permission revoked: ${e.message}")
                            null
                        } catch (e: IOException) {
                            Log.e(TAG, "Failed to create server socket: ${e.message}")
                            null
                        }
                        if (serverSocket == null) {
                            // No adapter / listen failed. Keep the transport
                            // alive (outbound RFCOMM peers still need RX) and
                            // retry listening on a slow cadence.
                            Thread.sleep(5_000)
                            continue
                        }
                        Log.i(TAG, "RFCOMM server socket listening")
                    }

                    val acceptStartNs = System.nanoTime()
                    try {
                        val socket = serverSocket?.accept(30_000) ?: continue
                        val device = socket.remoteDevice
                        Log.i(TAG, "Accepted connection from ${device.safeName()} (${device.address})")
                        onPeerConnected(device, socket)
                    } catch (e: SecurityException) {
                        if (!running.get()) break
                        Log.w(TAG, "RFCOMM accept blocked, Bluetooth permission revoked: ${e.message}")
                        try { serverSocket?.close() } catch (_: IOException) {}
                        serverSocket = null
                        Thread.sleep(5_000)
                    } catch (e: IOException) {
                        if (!running.get()) break
                        // A genuine 30s-elapsed accept throws a "timeout" and we
                        // just re-arm. But a bad/closed socket makes accept()
                        // throw almost immediately, and retrying with no delay
                        // spins this thread at 100% CPU. If it returned far
                        // faster than the timeout, the socket is likely dead —
                        // drop it so the top of the loop re-listens, and back
                        // off before retrying.
                        val elapsedMs = (System.nanoTime() - acceptStartNs) / 1_000_000
                        if (elapsedMs < 5_000) {
                            if (!e.message.orEmpty().contains("timeout", ignoreCase = true)) {
                                Log.w(TAG, "Accept error (${elapsedMs}ms): ${e.message} — recreating server socket")
                            }
                            try { serverSocket?.close() } catch (_: IOException) {}
                            serverSocket = null
                            Thread.sleep(1000)
                        }
                    }
                }
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                acceptLoopActive.set(false)
            }

            Log.i(TAG, "Accept thread stopped")
        }.start()
    }

    /**
     * Start the BT TX pump. While PTT is active, reads encoded frames from
     * Rust and enqueues them on every connected peer's bounded TX queue;
     * each peer's writer thread does the actual socket write. The pump
     * itself never blocks on a socket, so no single peer can stall TX to
     * the others.
     */
    fun startTxPump() {
        if (txPumpRunning.getAndSet(true)) return
        val generation = txPumpGeneration.begin()

        Thread {
            Thread.currentThread().name = "bt-tx-pump"
            val peerCountAtStart = connectedPeers.size
            Log.i(TAG, "BT TX pump started ($peerCountAtStart peers)")

            try {
                while (txPumpGeneration.isCurrent(generation) &&
                    txPumpRunning.get() && SassyTalkNative.isPttActive()
                ) {
                    if (connectedPeers.isEmpty()) {
                        Log.w(TAG, "BT TX pump: no peers, stopping")
                        break
                    }

                    // Get one encoded frame from Rust (mic -> encode -> wire frame)
                    val frameData = SassyTalkNative.btEncodeFrame()
                    if (frameData == null) {
                        // No audio data yet, wait for mic to fill buffer
                        Thread.sleep(2)
                        continue
                    }

                    // A stop + re-press while we were blocked above
                    // supersedes this pump: drop the frame rather than
                    // enqueue it out of order behind the new pump's frames.
                    if (!txPumpGeneration.isCurrent(generation)) break

                    // Guard frame size against the RX-side limit. The receiver
                    // rejects any frame with length <= 0 or > MAX_FRAME_SIZE, so
                    // sending one would be unreadable by peers (and risks receiver
                    // buffer issues). Skip it rather than transmitting garbage.
                    if (frameData.size <= 0 || frameData.size > MAX_FRAME_SIZE) {
                        Log.w(TAG, "BT TX pump: dropping oversized/empty frame (${frameData.size} bytes, max $MAX_FRAME_SIZE)")
                        continue
                    }

                    // Coalesce header + payload into ONE write. They used to
                    // be two write() calls = two L2CAP SDUs per frame, the
                    // 4-byte one wasting a credit/packet (~100 SDU/s at
                    // 50 fps). Framing is unchanged: [len:4 LE][payload].
                    // The same array is shared by every peer queue; writers
                    // only read it.
                    val framed = ByteArray(FRAME_HEADER_SIZE + frameData.size)
                    ByteBuffer.wrap(framed).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(frameData.size)
                    System.arraycopy(frameData, 0, framed, FRAME_HEADER_SIZE, frameData.size)

                    val nowMs = System.currentTimeMillis()
                    for (peer in connectedPeers.values) {
                        peer.txQueue.offer(
                            framed, nowMs,
                            maxAgeMs = TX_AUDIO_MAX_AGE_MS, droppable = true,
                        )
                    }

                    // Report (epoch, seq) for PTT_STOP_V2 / EOT_ACK tracking. The
                    // audio payload itself is encrypted so we can't recover this
                    // by decoding the frame — maintain it as plaintext plumbing
                    // metadata instead. The seq is purely local and only has to
                    // round-trip through the receiver's echo intact. Note this
                    // now fires on enqueue, not on socket write: a frame can
                    // still be dropped from a full/stale per-peer queue, which
                    // is exactly the loss EOT_ACK receipt (not this counter)
                    // is supposed to evidence.
                    val seq = txSeqCounter.getAndIncrement()
                    txFrameCallback?.invoke(txEpoch, seq)
                }
            } finally {
                // Only the current generation may clear the running flag: a
                // superseded pump exiting late must not mark its replacement
                // stopped (that was the two-pumps-reordering bug).
                if (txPumpGeneration.isCurrent(generation)) {
                    txPumpRunning.set(false)
                    // If the pump exited because all peers dropped, make sure
                    // `state` reflects DISCONNECTED rather than stale CONNECTED.
                    refreshState()
                }
                Log.i(TAG, "BT TX pump stopped")
            }
        }.start()
    }

    /** Stop the TX pump (called on PTT release) */
    fun stopTxPump() {
        // Invalidate first: any pump still alive is now superseded and will
        // exit at its next loop check even if a new press starts a new pump
        // before it unblocks.
        txPumpGeneration.invalidate()
        txPumpRunning.set(false)
    }

    /**
     * Queue a raw byte array for all connected peers (no length prefix
     * added). The caller is responsible for including any required framing.
     * Used by probe/heartbeat paths that pre-build the full wire frame.
     *
     * This used to write synchronously on the caller's thread, so a blocked
     * probe write blocked the RX thread that was echoing it. It now goes
     * through the same per-peer queue + writer as audio, which also keeps
     * probe bytes from interleaving with audio frames.
     */
    fun sendRaw(frame: ByteArray) {
        val nowMs = System.currentTimeMillis()
        for (peer in connectedPeers.values) {
            peer.txQueue.offer(
                frame, nowMs,
                maxAgeMs = TX_CONTROL_MAX_AGE_MS, droppable = false,
            )
        }
    }

    /**
     * Drain one peer's TX queue to its socket. One writer per peer: a peer
     * that stops reading blocks only its own writer (in write(), until the
     * socket is closed by removePeer/dead-peer detection/shutdown) while
     * its queue drops oldest/stale audio instead of growing or stalling
     * anyone else.
     */
    private fun startTxWriter(peer: ConnectedPeer) {
        Thread {
            Thread.currentThread().name = "bt-tx-${peer.device.address.takeLast(5)}"
            try {
                while (running.get() && !peer.closed) {
                    val entry = peer.txQueue.awaitPoll(100) { System.currentTimeMillis() }
                        ?: continue
                    // Single coalesced write per frame; the writer is the
                    // only thread that writes to this socket, so no lock
                    // is needed to prevent byte interleaving.
                    peer.output.write(entry.bytes)
                    peer.output.flush()
                    // Local write success is not liveness evidence.
                    peer.liveness.noteLocalWrite(System.currentTimeMillis())
                }
            } catch (e: SecurityException) {
                if (running.get() && !peer.closed) {
                    Log.w(TAG, "TX write blocked, Bluetooth permission revoked: ${e.message}")
                }
                removePeer(peer.device.address, peer)
            } catch (e: IOException) {
                if (running.get() && !peer.closed) {
                    Log.w(TAG, "TX write failed for ${peer.device.safeName()}: ${e.message}")
                }
                // Identity-checked: a stale writer must not remove the
                // fresh link that replaced this peer under the same address.
                removePeer(peer.device.address, peer)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }.start()
    }

    /** Disconnect all peers and stop */
    fun shutdown() {
        Log.i(TAG, "Shutting down BluetoothTransport")
        running.set(false)
        txPumpGeneration.invalidate()
        txPumpRunning.set(false)

        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
        try { l2capServer?.close() } catch (_: IOException) {}
        l2capServer = null
        l2capPsm = 0
        l2capOffers.clear()
        l2capUnsupported.clear()

        val addrs = (connectedPeers.keys + pendingPeers.keys).toList()
        addrs.forEach { removePeer(it) }

        forceDisconnected()
        SassyTalkNative.btDisconnected()
    }

    /** Disconnect a specific peer */
    fun disconnectPeer(address: String) {
        removePeer(address)
    }

    // ── Internal ──

    private fun onPeerConnected(device: BluetoothDevice, socket: BluetoothSocket) {
        val addr = device.address
        val peer = ConnectedPeer(
            device = device,
            socket = socket,
            input = socket.inputStream,
            output = socket.outputStream
        )

        // Admission: the socket starts PENDING, not as a peer. It cannot
        // displace an authenticated peer (the old duplicate-close let a
        // nearby unauthenticated device occupy the address slot and get
        // the real peer closed as the duplicate), cannot stack a second
        // pending socket on the same address, and pending sockets are
        // capped. Symmetric-connect duplicates land here too and are
        // closed the same way as before.
        when (BtPeerAdmission.decide(
            hasAuthenticatedPeer = connectedPeers.containsKey(addr),
            hasPendingPeer = pendingPeers.containsKey(addr),
            pendingCount = pendingPeers.size,
            maxPending = MAX_PENDING_PEERS,
        )) {
            BtPeerAdmission.Decision.ADMIT_PENDING -> Unit
            else -> {
                Log.i(TAG, "Closing unauthenticated socket from $addr (duplicate or pending cap)")
                try { socket.close() } catch (_: IOException) {}
                return
            }
        }
        if (pendingPeers.putIfAbsent(addr, peer) != null) {
            try { socket.close() } catch (_: IOException) {}
            return
        }

        // Writer first so auth frames reach the socket through this
        // peer's queue, RX next (it receives the hello), then challenge.
        // Both sides do this on every socket, inbound or outbound, so
        // each direction is proven independently. Promotion happens in
        // handleAuthHello(). Pending peers receive no audio: the TX pump
        // and sendRaw only enqueue to connectedPeers.
        startTxWriter(peer)
        startRxThread(peer)
        startAuthSweeper()
        sendAuthChallenge(peer)
        Log.i(TAG, "Socket from ${device.safeName()} pending authentication")
    }

    /** Send this socket's random challenge; the peer must bind it in a sealed hello. */
    private fun sendAuthChallenge(peer: ConnectedPeer) {
        val payload = ByteArray(AUTH_CHALLENGE_LEN)
        System.arraycopy(CHANNEL_SYNC_MAGIC, 0, payload, 0, CHANNEL_SYNC_MAGIC.size)
        payload[3] = AUTH_CHALLENGE_TYPE
        ByteBuffer.wrap(payload, 4, 8).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(peer.auth.challengeNonce)
        peer.lastChallengeSentMs = System.currentTimeMillis()
        writeFramed(peer, payload)
    }

    /**
     * Answer a peer's challenge with a hello sealed under the room key via
     * the existing AuthenticatedControlPlane envelope. The challenge nonce
     * rides in the heartbeat epoch field; the frame is consumed by the
     * peer's transport for authentication only and never forwarded to the
     * control-plane dispatcher, so the epoch value has no liveness meaning.
     * If there is no room session yet seal() returns null and we stay
     * silent — the peer re-challenges every AUTH_RETRY_MS until its
     * pending deadline, by which time the session may exist.
     */
    private fun answerAuthChallenge(peer: ConnectedPeer, nonce: Long) {
        val inner = ControlFrame.encodeHeartbeat(
            epoch = nonce,
            seq = 0,
            tsMs = System.currentTimeMillis(),
            state = PresenceState.LISTENING,
            rttMs = 0,
            caps = 0,
        )
        val sealed = AuthenticatedControlPlane.seal(inner) ?: run {
            Log.w(TAG, "Cannot answer auth challenge: no room session yet")
            return
        }
        val payload = ByteArray(4 + sealed.size)
        System.arraycopy(CHANNEL_SYNC_MAGIC, 0, payload, 0, CHANNEL_SYNC_MAGIC.size)
        payload[3] = AUTH_HELLO_TYPE
        System.arraycopy(sealed, 0, payload, 4, sealed.size)
        writeFramed(peer, payload)
    }

    /**
     * Verify a hello and, on success, promote the socket to a counted
     * peer. AEAD-open under the room key (existing envelope, incl. its
     * age + replay window) proves membership; PendingPeerAuth additionally
     * rejects our own hello reflected back and hellos bound to another
     * socket's challenge.
     */
    private fun handleAuthHello(peer: ConnectedPeer, payload: ByteArray) {
        val addr = peer.device.address
        if (connectedPeers[addr] === peer) return // already authenticated
        val envelope = payload.copyOfRange(4, payload.size)
        val verified = AuthenticatedControlPlane.open(envelope) ?: run {
            Log.w(TAG, "Rejected unauthenticated hello from $addr (bad seal/replay/wrong room)")
            return
        }
        val inner = ControlFrame.decode(verified.innerFrame) ?: return
        if (inner.opcode != ControlFrame.OP_HEARTBEAT || inner.payload.size < 8) return
        val helloNonce = ByteBuffer.wrap(inner.payload)
            .order(ByteOrder.LITTLE_ENDIAN).long
        val selfId = try { InstallId.get(context) } catch (_: Throwable) { "" }
        if (!peer.auth.acceptHello(
                senderId = verified.senderId,
                selfSenderId = selfId,
                helloNonce = helloNonce,
                nowMs = System.currentTimeMillis(),
            )
        ) {
            Log.w(TAG, "Rejected hello from $addr (reflection, wrong challenge, or expired)")
            return
        }
        promotePeer(peer)
    }

    /** PENDING -> counted peer: the only path into connectedPeers. */
    private fun promotePeer(peer: ConnectedPeer) {
        val addr = peer.device.address
        if (!pendingPeers.remove(addr, peer)) return
        if (connectedPeers.putIfAbsent(addr, peer) != null) {
            // An authenticated peer took the address meanwhile; never
            // displace it.
            peer.closed = true
            try { peer.socket.close() } catch (_: IOException) {}
            return
        }
        // Liveness grace runs from authentication, not socket connect.
        // The hello that just promoted this socket is RX evidence.
        peer.liveness.noteRx(System.currentTimeMillis())
        peerCount.set(connectedPeers.size)
        refreshState()
        SassyTalkNative.btConnected()
        sendChannelSync(peer)
        startDeadPeerMonitor()
        Log.i(TAG, "Peer authenticated: ${peer.device.safeName()}, total peers: ${connectedPeers.size}")
    }

    /**
     * Expire pending sockets that prove nothing by their deadline, and
     * re-challenge the rest (covers a room session that was not loaded
     * yet at connect time). Runs only while pending sockets exist.
     */
    private fun startAuthSweeper() {
        if (authSweeperRunning.getAndSet(true)) return
        Thread {
            Thread.currentThread().name = "bt-auth-sweeper"
            try {
                while (pendingPeers.isNotEmpty()) {
                    Thread.sleep(500)
                    val now = System.currentTimeMillis()
                    for ((addr, peer) in pendingPeers) {
                        if (peer.auth.expire(now)) {
                            Log.w(TAG, "Closing unauthenticated socket from $addr (no proof within ${PENDING_AUTH_TIMEOUT_MS}ms)")
                            removePeer(addr, peer)
                        } else if (now - peer.lastChallengeSentMs >= AUTH_RETRY_MS) {
                            sendAuthChallenge(peer)
                        }
                    }
                }
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                authSweeperRunning.set(false)
            }
        }.start()
    }

    /**
     * Queue one length-prefixed auth frame on the peer's TX queue.
     * Auth writes used to go directly to the socket under a lock; with
     * the per-peer writer owning the socket, a direct write could
     * interleave bytes with queued audio/sync frames.
     */
    private fun writeFramed(peer: ConnectedPeer, payload: ByteArray) {
        val framed = ByteArray(FRAME_HEADER_SIZE + payload.size)
        ByteBuffer.wrap(framed).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size)
        System.arraycopy(payload, 0, framed, FRAME_HEADER_SIZE, payload.size)
        peer.txQueue.offer(
            framed, System.currentTimeMillis(),
            maxAgeMs = TX_CONTROL_MAX_AGE_MS, droppable = false,
        )
    }

    /**
     * Send channel sync message to a newly connected peer.
     * Format: [0xFF][0xFF][0x53][0x01][channel:1] — a reserved 5-byte control
     * frame (magic + type byte) that real audio frames cannot collide with.
     */
    private fun sendChannelSync(peer: ConnectedPeer) {
        // Queued, not written directly: the dead-peer monitor calls this
        // every keepalive interval, and a direct write to a half-open peer
        // could block the monitor (and, via the old shared output lock, the
        // TX pump) indefinitely.
        val channel = SassyTalkNative.getChannel()
        val syncMsg = byteArrayOf(
            CHANNEL_SYNC_MAGIC[0], CHANNEL_SYNC_MAGIC[1], CHANNEL_SYNC_MAGIC[2],
            CHANNEL_SYNC_TYPE, channel.toByte()
        )
        val framed = ByteArray(FRAME_HEADER_SIZE + syncMsg.size)
        ByteBuffer.wrap(framed).order(ByteOrder.LITTLE_ENDIAN).putInt(syncMsg.size)
        System.arraycopy(syncMsg, 0, framed, FRAME_HEADER_SIZE, syncMsg.size)
        peer.txQueue.offer(
            framed, System.currentTimeMillis(),
            maxAgeMs = TX_CONTROL_MAX_AGE_MS, droppable = false,
        )
    }

    /**
     * Start an RX thread for a connected peer.
     * Reads length-prefixed frames from the socket, reassembles, and passes to Rust for decoding.
     */
    private fun startRxThread(peer: ConnectedPeer) {
        Thread {
            Thread.currentThread().name = "bt-rx-${peer.device.address.takeLast(5)}"
            Log.i(TAG, "RX thread started for ${peer.device.safeName()}")

            val headerBuf = ByteArray(FRAME_HEADER_SIZE)

            try {
                while (running.get() && peer.socket.isConnected) {
                    // Read frame header (4 bytes, little-endian length)
                    readFully(peer.input, headerBuf, FRAME_HEADER_SIZE)

                    val frameLen = ByteBuffer.wrap(headerBuf)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .getInt()

                    if (frameLen <= 0 || frameLen > MAX_FRAME_SIZE) {
                        // The stream has no resync marker: skipping only the
                        // header would read this frame's payload as the next
                        // header and garble every frame after it. Drop the
                        // link and let the dial logic re-establish it.
                        throw IOException("invalid frame length $frameLen")
                    }

                    // Read frame payload
                    val payload = ByteArray(frameLen)
                    readFully(peer.input, payload, frameLen)

                    // The ONLY liveness update in the transport: a full
                    // frame arrived from the peer. This covers audio,
                    // probe echoes, and the channel-sync keepalive handled
                    // just below — an idle peer's sync every 3 s is what
                    // keeps a healthy silent link from looking dead.
                    peer.liveness.noteRx(System.currentTimeMillis())

                    // Authentication frames first, in either state: a
                    // challenge is answered even if we already promoted
                    // this socket (asymmetric promotion must converge),
                    // and a hello is what promotes a pending socket.
                    if (frameLen >= 4 &&
                        payload[0] == CHANNEL_SYNC_MAGIC[0] &&
                        payload[1] == CHANNEL_SYNC_MAGIC[1] &&
                        payload[2] == CHANNEL_SYNC_MAGIC[2] &&
                        (payload[3] == AUTH_CHALLENGE_TYPE || payload[3] == AUTH_HELLO_TYPE)
                    ) {
                        if (payload[3] == AUTH_CHALLENGE_TYPE) {
                            if (frameLen == AUTH_CHALLENGE_LEN) {
                                val nonce = ByteBuffer.wrap(payload, 4, 8)
                                    .order(ByteOrder.LITTLE_ENDIAN).long
                                answerAuthChallenge(peer, nonce)
                            }
                        } else {
                            handleAuthHello(peer, payload)
                        }
                        continue
                    }

                    // Pending sockets get nothing else acted on: no
                    // channel-sync, no probe echo, no decode of (possibly
                    // replayed) ciphertext into native. Their frames are
                    // dropped until the hello promotes them.
                    if (connectedPeers[peer.device.address] !== peer) {
                        continue
                    }

                    // Check if it's a channel sync message: reserved 5-byte
                    // control frame [0xFF][0xFF][0x53][0x01][channel]. The full
                    // magic + type byte makes this unambiguous so real audio
                    // frames (even 5-byte ones) cannot be misread as sync.
                    if (frameLen == CHANNEL_SYNC_LEN &&
                        payload[0] == CHANNEL_SYNC_MAGIC[0] &&
                        payload[1] == CHANNEL_SYNC_MAGIC[1] &&
                        payload[2] == CHANNEL_SYNC_MAGIC[2] &&
                        payload[3] == CHANNEL_SYNC_TYPE) {
                        val remoteChannel = payload[4].toInt() and 0xFF
                        Log.i(TAG, "RX: channel sync received: ch=$remoteChannel from ${peer.device.safeName()}")
                        // Optionally sync local channel (or just log for now)
                        continue
                    }

                    // Probe frames are sent via sendRaw() as unencrypted V2-framed
                    // bytes: the V2 length field IS the RFCOMM length header, so the
                    // full V2 frame is `headerBuf + payload`. Regular audio frames
                    // are AES-GCM ciphertext and will NOT have a real V2 epoch — so
                    // we only treat a frame as V2 if the decoded epoch matches the
                    // reserved probe-marker sentinel (-1L). Otherwise ciphertext
                    // whose random leading bytes happen to parse as a valid V2
                    // frame would pollute lastRxSeq/lastRxEpoch and trigger bogus
                    // RECV_ACKs with garbage values.
                    val fullFrame = ByteArray(FRAME_HEADER_SIZE + frameLen)
                    System.arraycopy(headerBuf, 0, fullFrame, 0, FRAME_HEADER_SIZE)
                    System.arraycopy(payload, 0, fullFrame, FRAME_HEADER_SIZE, frameLen)
                    if (AudioFrameV2.isV2(fullFrame)) {
                        val frame = AudioFrameV2.decode(fullFrame)
                        if (frame != null && frame.epoch == -1L &&
                            (frame.seq == -1 || frame.seq == -2)) {
                            // Probe request or echo — fire V2 callbacks and skip
                            // regular-audio playback path entirely.
                            audioFrameV2Callback?.invoke(peer.device.address, frame)
                            audioFrameCallback?.invoke(peer.device.address, frame.epoch, frame.seq)
                            continue
                        }
                    }

                    // Audio frame — pass to Rust for decoding and playback.
                    // BT wire frames carry their own (sender_id, timestamp) metadata
                    // but no V2 (epoch, seq); the encrypted payload can't be probed
                    // for those without false positives (see comment above). Fire the
                    // callback with sentinel 0/0 so the coordinator can still update
                    // lastRxPeerId, kick the RECV_ACK loop, and re-arm the
                    // peer-speaking UI timeout — handleRecvAck only uses receipt
                    // (not the values) for the reachingPeer signal.
                    if (SassyTalkNative.btDecodeFrame(payload)) {
                        audioFrameCallback?.invoke(peer.device.address, 0L, 0)
                    }
                }
            } catch (e: SecurityException) {
                if (running.get()) {
                    Log.w(TAG, "RX blocked, Bluetooth permission revoked: ${e.message}")
                }
            } catch (e: IOException) {
                if (running.get()) {
                    Log.w(TAG, "RX thread error for ${peer.device.safeName()}: ${e.message}")
                }
            } catch (e: RuntimeException) {
                // A decode/callback failure must not leave a zombie peer
                // counted forever with TX still writing to it.
                if (running.get()) {
                    Log.w(TAG, "RX thread failed for ${peer.device.safeName()}: ${e.message}")
                }
            } finally {
                // Identity-checked: if this socket was already replaced by a
                // fresh link for the same address, do not close the new one.
                removePeer(peer.device.address, peer)
            }
            Log.i(TAG, "RX thread stopped for ${peer.device.safeName()}")
        }.start()
    }

    /**
     * Read exactly `count` bytes from the input stream (blocking).
     * Handles partial reads from RFCOMM sockets.
     */
    @Throws(IOException::class)
    private fun readFully(input: InputStream, buffer: ByteArray, count: Int) {
        var offset = 0
        while (offset < count) {
            val bytesRead = input.read(buffer, offset, count - offset)
            if (bytesRead == -1) {
                throw IOException("read failed, socket might closed or timeout, read ret: -1")
            }
            offset += bytesRead
        }
    }

    private fun removePeer(address: String) {
        val peer = connectedPeers.remove(address)
            ?: pendingPeers.remove(address)
            ?: return
        // The other map may hold a different socket for this address only
        // if it was admitted after this one left it; remove ours there too
        // identity-checked so we never close someone else's link.
        pendingPeers.remove(address, peer)
        finishRemovePeer(address, peer)
    }

    /** Remove only if [expected] is still filed under [address] in either map. */
    private fun removePeer(address: String, expected: ConnectedPeer) {
        val wasConnected = connectedPeers.remove(address, expected)
        val wasPending = pendingPeers.remove(address, expected)
        if (!wasConnected && !wasPending) return
        finishRemovePeer(address, expected)
    }

    private fun finishRemovePeer(address: String, peer: ConnectedPeer) {
        peer.closed = true
        peer.txQueue.clear()
        val wasCounted = peer.auth.countsAsPeer()
        peerCount.set(connectedPeers.size)

        try { peer.socket.close() } catch (_: IOException) {}

        Log.i(TAG, "Peer removed: ${peer.device.safeName()} ($address), remaining: ${connectedPeers.size}")

        refreshState()
        if (wasCounted && connectedPeers.isEmpty()) {
            SassyTalkNative.btDisconnected()
        }
    }

    /**
     * Periodically check for dead peers (no activity within timeout).
     */
    private var deadPeerMonitorRunning = AtomicBoolean(false)

    private fun startDeadPeerMonitor() {
        if (deadPeerMonitorRunning.getAndSet(true)) return

        Thread {
            Thread.currentThread().name = "bt-dead-peer"
            while (running.get() && connectedPeers.isNotEmpty()) {
                Thread.sleep(KEEPALIVE_INTERVAL_MS)

                // Keepalive: an idle link carries no audio, so without this
                // two silent peers looked dead after 10 s, the socket was
                // closed and re-dialed, and a PTT press inside the gap was
                // refused as "still linking". The channel-sync frame is
                // ignored by the receiver beyond refreshing its liveness.
                for (peer in connectedPeers.values) {
                    sendChannelSync(peer)
                }

                // Dead = nothing RECEIVED for the timeout. Our own
                // keepalive writes above deliberately do not count: that
                // was the self-defeating half-open bug. The peer's own
                // channel-sync (sent by its monitor every 3 s, stamped in
                // our RX thread) is the idle-link evidence.
                val now = System.currentTimeMillis()
                val deadPeers = connectedPeers.entries.filter { (_, peer) ->
                    peer.liveness.isDead(now, DEAD_PEER_TIMEOUT_MS)
                }

                for ((addr, peer) in deadPeers) {
                    Log.w(TAG, "Dead peer detected: $addr (nothing received for ${DEAD_PEER_TIMEOUT_MS}ms)")
                    removePeer(addr, peer)
                }
            }
            deadPeerMonitorRunning.set(false)
        }.start()
    }
}
