// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-YDXTQIFHTVCL
package com.sassyconsulting.sassytalkie

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.sassyconsulting.sassytalkie.BuildConfig
import com.sassyconsulting.sassytalkie.audio.HeadsetMicRouter
import com.sassyconsulting.sassytalkie.audio.RxAudioRouteKeeper
import com.sassyconsulting.sassytalkie.debug.AudioTelemetry
import com.sassyconsulting.sassytalkie.license.Entitlements
import com.sassyconsulting.sassytalkie.service.BluetoothTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest

/**
 * Foreground service that keeps SassyTalkie alive while in use.
 *
 * Responsibilities:
 * 1. Holds a WiFi MulticastLock so the OS delivers multicast UDP packets
 *    (Android filters multicast by default to save battery).
 * 2. Holds a partial WakeLock so audio threads aren't killed when the
 *    screen turns off.
 * 3. Shows a persistent notification so the user knows the radio is on
 *    and the system won't kill us.
 *
 * Lifecycle:
 *   MainActivity.onCreate → startForegroundService(intent)
 *   MainActivity.onDestroy → stopService(intent)
 *   DevicePickerScreen "Join WiFi" → service.acquireMulticastLock()
 *   MainScreen "Disconnect" → service.releaseMulticastLock()
 */
class WalkieService : Service() {

    companion object {
        private const val TAG = "WalkieService"
        private const val CHANNEL_ID = "sassytalkie_radio"
        private const val EMERGENCY_CHANNEL_ID = "sassytalkie_emergency"
        private const val EMERGENCY_NOTIFICATION_TAG = "peer_emergency"
        private const val NOTIFICATION_ID = 1
        const val ACTION_TOGGLE_PTT = "com.sassyconsulting.sassytalkie.action.TOGGLE_PTT"
        /** Sent by [SassyTalkFcmService] when an inbound wake push arrives. */
        const val ACTION_WAKE = "com.sassyconsulting.sassytalkie.action.WAKE"
        const val EXTRA_ROOM = "room"
        /** Relay clock (ms) at which the wake push was sent. */
        const val EXTRA_WAKE_TS = "wake_ts"
        private const val RELAY_STATE_PREFS = "sassy_relay_state"
        private const val KEY_LAST_AUDIO_MS = "last_audio_ms"

        /** True while a WalkieService instance exists (sticky radio FGS). */
        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * How long focus + comm-mode stay engaged after the last inbound
         * audio frame. 5s covers the natural pause between rapid back-and-
         * forth ("copy?" "yeah"), so the second burst plays without paying
         * the setup cost. Longer would keep the phone line "busy" past
         * conversational usefulness; shorter would chop every reply.
         */
        private const val RX_STAY_HOT_MS: Long = 5_000L
    }

    inner class LocalBinder : Binder() {
        fun getService(): WalkieService = this@WalkieService
    }

    private val binder = LocalBinder()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastWakeRenewMs = 0L
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK -> {
                hasAudioFocus = true
                try { SassyTalkNative.reassertRxRoute() } catch (_: Throwable) {}
            }
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                hasAudioFocus = false
                pttCoordinator?.forceStop("audio-focus-loss")
            }
        }
    }
    private var rxWakeHoldJob: Job? = null
    private var inboundAudioWatchJob: Job? = null
    private var processLifecycleObserver: DefaultLifecycleObserver? = null
    private var rxRouteKeeper: RxAudioRouteKeeper? = null
    /** BT headset mic pin, burst-scoped only (line free when idle). */
    private var headsetMicRouter: HeadsetMicRouter? = null
    private var headsetMicReleaseJob: Job? = null
    @Volatile private var rxRouteActive = false
    @Volatile private var txRouteActive = false
    /** Jitter frames preferred while the UI process is in the foreground. */
    @Volatile private var foregroundJitterFrames: Int = 3
    @Volatile private var backgroundJitterApplied = false

    // SupervisorJob so a failure in one child (cohort snapshotter, telemetry
    // bridge, kickCellularReconnect) doesn't cascade-cancel the others.
    // Without it, a single uncaught exception silently kills every long-
    // lived coroutine in this service.
    private val serviceScope = CoroutineScope(Dispatchers.Default + kotlinx.coroutines.SupervisorJob())

    private var cohortSnapshotJob: Job? = null
    private var telemetryBridgeJob: Job? = null
    private lateinit var emergencyAuditStore: EmergencyAuditStore
    @Volatile private var lastActivityMs = System.currentTimeMillis()

    // Tracks the toggle state for the notification's PTT action — flipped only
    // when the action button is tapped from the shade, NOT for in-app PTT.
    @Volatile
    private var notificationPttActive = false
    private var pttToggleReceiver: BroadcastReceiver? = null

    // BLE + RFCOMM
    var bleSignaling: BleSignalingService? = null
        private set
    var btTransport: BluetoothTransport? = null
        private set
    var pttCoordinator: PttCoordinator? = null
        private set
    private var bleInitialized = false
    /** Set in onDestroy; late resumeRadio/initBleTransport calls must not start anything. */
    @Volatile private var destroyed = false

    // ── Service lifecycle ──

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        Log.i(TAG, "Service created")
        // Remembered across a process kill so the restarted radio can ask the
        // relay for the part of a call it missed while it was down.
        val relayState = getSharedPreferences(RELAY_STATE_PREFS, MODE_PRIVATE)
        CellularWebSocketClient.audioAliveSink = { ms ->
            relayState.edit().putLong(KEY_LAST_AUDIO_MS, ms).apply()
        }
        createNotificationChannel()
        registerPttToggleReceiver()
        emergencyAuditStore = EmergencyAuditStore(this)
        SassyTalkNative.auditHook = { event, detail ->
            try { emergencyAuditStore.append(event, detail) } catch (_: Throwable) {}
        }
        SessionWipe.applyManagedWipeIfRequested(this, emergencyAuditStore)
        ProfileChecker.profileKind(this)
        // Exists independently of Bluetooth so relay-only PTT and SOS remain
        // available when the adapter is off or permissions are denied.
        pttCoordinator = PttCoordinator().also {
            it.maxTxMs = ManagedConfig.maxTxMs(this)
            it.presenceSensor = PresenceSensor(applicationContext)
            wireCoordinatorCallbacks(it)
            it.restoreLocalEmergencyIndicator(emergencyAuditStore.selfActive)
            observePeerEmergencies(it)
        }
        // Snapshotter is keyed to service lifetime, not multicast.
        // getActiveCohortId() guard makes it a no-op when no channel has an
        // active session — so it's safe to run regardless of transport.
        startCohortSnapshotter()
        startTelemetryBridgeIfNeeded()
        startIdleWatchdog()
        // Notification can mirror captions, but the service must NOT acquire the
        // recognizer mic — that held AudioRecord for the whole radio session and
        // drained battery in the background. Mic ownership is UI + process-foreground.
        try {
            com.sassyconsulting.sassytalkie.translate.LiveTranslationBridge.init(this)
        } catch (t: Throwable) {
            Log.w(TAG, "LiveTranslationBridge init failed: ${t.message}")
        }
        startTranslationNotificationBridge()
        // Hand Context to native so RX routing can reach AudioManager even
        // when the UI has not run AppNavigation yet (FCM wake → FGS).
        try {
            SassyTalkNative.appContext = applicationContext
            SassyTalkNative.initContext(applicationContext)
            SassyTalkNative.setSpeakerphonePreference(
                getSharedPreferences("sassy_settings", MODE_PRIVATE)
                    .getBoolean("speakerphone_on", true),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "native audio-route init: ${t.message}")
        }
        // Do NOT request audio focus here. Holding focus with
        // USAGE_VOICE_COMMUNICATION for the whole service lifetime tells
        // Android "a voice call is in progress" — the volume rocker snaps
        // to STREAM_VOICE_CALL and the telephony stack treats the phone
        // line as busy, which blocks conference-call add-line and normal
        // dialer routing. Focus is now scoped to actual RX bursts by
        // [noteInboundRx]/[rxWakeHoldJob].
        startInboundAudioWatch()
        registerProcessLifecycleForJitter()
        startRxAudioRouteKeeper()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Service started action=${intent?.action}")

        // Wake-intent fast path: skip the foreground promotion entirely.
        // startForeground with FOREGROUND_SERVICE_TYPE_MICROPHONE from a
        // background-launched service throws on Android 14+ (BackgroundService
        // StartNotAllowedException). The MainActivity launch fired alongside
        // the wake handles real foreground promotion via the standard
        // onStart path; this branch just runs the reconnect work.
        if (intent?.action == ACTION_WAKE) {
            val room = intent.getStringExtra(EXTRA_ROOM)
            Log.i(TAG, "WAKE intent received room=${room?.take(8)}")
            // Someone is about to talk. The push only holds the CPU while its
            // handler runs; without our own wake lock the phone went back to
            // sleep before the relay socket was up again, and the wake did
            // nothing. Incoming audio renews it; otherwise it lapses by itself.
            renewActivityWakeLock()
            // Lets the reconnect ask the relay for the audio that woke us.
            CellularWebSocketClient.noteWakePush(intent.getLongExtra(EXTRA_WAKE_TS, 0L))
            serviceScope.launch { kickCellularReconnect() }
            // Stay sticky. The wake only reaches a service that is already
            // running in the foreground (see FcmWakePolicy), and the return
            // value of the latest start decides whether Android restarts the
            // service after killing the process. NOT_STICKY here meant one
            // wake push switched that restart, and so resumeRadio, off.
            return START_STICKY
        }

        try {
            // On API 34+ the foreground service type must be passed explicitly or
            // the system raises MissingForegroundServiceTypeException and kills us.
            //
            // FOREGROUND_SERVICE_TYPE_MICROPHONE is OR'd in for API 34+ so the new
            // PttAudioPipeline (com.sassyconsulting.sassytalkie.audio) can keep
            // AudioRecord alive in the background. The Rust pipeline historically
            // captured under mediaPlayback, which API 34 deprecates for mic input.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        buildNotification("Radio standby", showPttAction = false),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } catch (e: Exception) {
                    // A system restart (null intent) happens in the background,
                    // where some builds refuse the microphone type. Without the
                    // fallback the service stopped and was never restarted, so
                    // the phone stayed unreachable. Receiving needs no mic; the
                    // mic watchdog already drops a press it can't capture for.
                    if (intent != null) throw e
                    Log.w(TAG, "startForeground with microphone refused on restart (${e.message}); retrying without it")
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        buildNotification("Radio standby", showPttAction = false),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    )
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification("Radio standby", showPttAction = false),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, buildNotification("Radio standby", showPttAction = false))
            }
        } catch (e: Exception) {
            // Foreground promotion failed (denied permission, policy, etc). Stop
            // the service cleanly rather than let the OS crash the whole app.
            Log.e(TAG, "startForeground failed: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        // A null intent means the system restarted this sticky service after
        // killing the process. Nothing else will bring the radio back: the
        // transports used to be started only by the open UI, so the phone sat
        // in standby, unreachable, until the user opened the app.
        if (intent == null) {
            Log.i(TAG, "Restarted by the system — resuming the radio without the UI")
            CellularWebSocketClient.noteSystemRestart(
                getSharedPreferences(RELAY_STATE_PREFS, MODE_PRIVATE).getLong(KEY_LAST_AUDIO_MS, 0L),
                System.currentTimeMillis(),
            )
            serviceScope.launch { resumeRadio("system-restart") }
        }

        return START_STICKY
    }

    /**
     * Bring the radio up from the service alone: the same start-up and
     * connection the radio screen would run. Only when an app launch would go
     * straight to the radio (profile set, session saved, entitled) and the
     * microphone permission is held. Safe alongside the UI: start-up and
     * connecting are both serialized, and an existing connection is kept.
     */
    private suspend fun resumeRadio(reason: String) {
        // serviceScope has no exception handler, and this sticky service runs
        // it after a system restart: an uncaught throw here (encrypted prefs,
        // native init) would crash the process and loop with no UI to stop it.
        try {
            resumeRadioUnguarded(reason)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "resumeRadio($reason) failed: ${t.message}", t)
        }
    }

    private suspend fun resumeRadioUnguarded(reason: String) {
        val micGranted = androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val entitled = com.sassyconsulting.sassytalkie.license.TrialGate.mayUseRadio(this)
        if (!micGranted || !entitled) {
            Log.i(TAG, "resumeRadio($reason) skipped: mic=$micGranted entitled=$entitled")
            return
        }
        val boot = RadioBootstrap.ensure(applicationContext)
        if (!RadioBootstrap.mayResumeWithoutUi(micGranted, entitled, boot)) {
            Log.i(
                TAG,
                "resumeRadio($reason) skipped: native=${boot.nativeReady} " +
                    "profile=${boot.profileSet} session=${boot.sessionActive}",
            )
            return
        }
        withContext(Dispatchers.IO) { initBleTransport() }
        val autoConnect = com.sassyconsulting.sassytalkie.ui.AutoConnectManager.shared(applicationContext)
        // Re-checked once the connect lock is ours: the UI may have ended the
        // session or locked the radio while this waited behind its connect.
        val connected = autoConnect.ensureConnected(this) {
            !destroyed &&
                !SassyTalkNative.getSessionId().isNullOrBlank() &&
                com.sassyconsulting.sassytalkie.license.TrialGate.mayUseRadio(this)
        }
        if (connected) {
            try { SassyTalkNative.setCacheMode(SassyTalkNative.CACHE_MODE_QUEUE) } catch (_: Throwable) {}
        }
        Log.i(TAG, "resumeRadio($reason): connected=$connected")
    }

    /**
     * Force the cellular relay client to reconnect if it's disconnected.
     * Safe to call from any thread — guards against double-connect.
     *
     * When the wake arrives in a process where nothing has started the radio
     * (no relay client after a short wait for a UI that is starting up), the
     * service brings the radio up itself through [resumeRadio].
     */
    private suspend fun kickCellularReconnect() {
        if (!com.sassyconsulting.sassytalkie.license.TrialGate.mayUseRadio(this)) {
            Log.i(TAG, "kickCellularReconnect: not entitled — skipping relay connect")
            return
        }
        // A UI that is starting up wires the relay client within a moment.
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            val coord = pttCoordinator
            val client = coord?.cellularClient
            if (client != null) {
                // "Connected" is not enough after a sleep: the relay drops a
                // socket that was silent for 8 s, and OkHttp has not noticed
                // yet. Trusting it here is why a wake push did nothing.
                if (client.reviveIfStale("wake push")) return
                if (client.isConnected()) {
                    Log.d(TAG, "kickCellularReconnect: already connected, skipping")
                    return
                }
                Log.i(TAG, "kickCellularReconnect: triggering connect()")
                try { client.connect() } catch (t: Throwable) {
                    Log.w(TAG, "cellular connect() threw: ${t.message}")
                }
                return
            }
            kotlinx.coroutines.delay(500)
        }
        // No relay client: nothing has started the radio in this process.
        // Do it here rather than wait for a UI that may never open.
        resumeRadio("wake")
    }

    /**
     * Force a full WS teardown + reconnect. Unlike [kickCellularReconnect],
     * this does NOT skip when isConnected() returns true — it explicitly
     * disconnects first. Use this after the Rust session room changes
     * (QR generate / QR scan / share-link import), where the WS may still
     * appear "connected" to the OLD room and silently drop everything sent
     * for the new one.
     *
     * Public so SessionShareLink + QRAuthScreen can invoke it directly via
     * a service binder reference.
     */
    fun forceCellularReconnect() {
        if (!com.sassyconsulting.sassytalkie.license.TrialGate.mayUseRadio(this)) {
            Log.i(TAG, "forceCellularReconnect: not entitled — skipping relay connect")
            return
        }
        serviceScope.launch {
            // Brief window in case pttCoordinator is mid-initialization — but
            // don't wait long. If the coordinator doesn't exist this is the
            // Auth-screen-first-generate case: there's no live WS to bounce.
            // The natural Auth → Main navigation will spin up a fresh
            // cellular client against whatever room Rust has set, which
            // already includes the new session_id (Rust's set_cellular_room
            // ran synchronously inside nativeGenerateChannelQR before this
            // Kotlin path fires). Bail quickly so we don't sit in a 15 s
            // dead wait every time the host generates from a cold start.
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline) {
                val client = pttCoordinator?.cellularClient
                if (client != null) {
                    val room = SassyTalkNative.getSessionId()?.take(8) ?: "?"
                    try {
                        Log.i(TAG, "forceCellularReconnect: disconnect → reconnect room=$room")
                        client.disconnect()
                    } catch (t: Throwable) {
                        Log.w(TAG, "force disconnect threw: ${t.message}")
                    }
                    // Small grace gap so the prior socket close completes before
                    // we open the new one; otherwise OkHttp can collapse the
                    // second connect into the closing of the first.
                    kotlinx.coroutines.delay(150)
                    try {
                        client.connect()
                        Log.i(TAG, "forceCellularReconnect: connect issued room=$room")
                    } catch (t: Throwable) {
                        Log.w(TAG, "force connect threw: ${t.message}")
                    }
                    return@launch
                }
                kotlinx.coroutines.delay(200)
            }
            // No coordinator yet — that's fine. Rust already updated the
            // room, and the next time MainScreen mounts autoConnect will
            // create a fresh cellular client against the new room.
            Log.d(TAG, "forceCellularReconnect: no PttCoordinator yet — relying on Main-mount autoConnect to pick up new room")
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        Log.i(TAG, "Service destroyed")
        CellularWebSocketClient.audioAliveSink = null
        isRunning = false
        destroyed = true
        // The connection manager outlives this service (it is process-wide);
        // drop its reference to us before our coordinator goes away.
        com.sassyconsulting.sassytalkie.ui.AutoConnectManager.shared(applicationContext).detach(this)
        pttCoordinator?.forceStop("service-destroy")
        stopTranslationNotificationBridge()
        stopCohortSnapshotter()
        stopTelemetryBridge()
        stopInboundAudioWatch()
        unregisterProcessLifecycleForJitter()
        stopRxAudioRouteKeeper()
        abandonRadioAudioFocus()
        shutdownBleTransport()
        pttCoordinator?.shutdown()
        pttCoordinator = null
        serviceScope.cancel()
        releaseMulticastLock()
        releaseWakeLock()
        unregisterPttToggleReceiver()
        // Explicitly remove the ongoing notification so it doesn't linger in the
        // shade after the service itself is gone.
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed: ${e.message}")
        }
        super.onDestroy()
    }

    // ── Notification PTT toggle receiver ──

    /**
     * Lets the user start/stop a transmission from the notification shade
     * without opening the app. Required by the FOREGROUND_SERVICE_MICROPHONE
     * demo: the user must be able to acknowledge and act on the foreground
     * service from the notification itself.
     */
    private fun registerPttToggleReceiver() {
        if (pttToggleReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_TOGGLE_PTT) return
                handleNotificationPttToggle()
            }
        }
        val filter = IntentFilter(ACTION_TOGGLE_PTT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        pttToggleReceiver = receiver
    }

    private fun unregisterPttToggleReceiver() {
        pttToggleReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        pttToggleReceiver = null
        notificationPttActive = false
    }

    private fun handleNotificationPttToggle() {
        try {
            val coord = pttCoordinator
            // Derive toggle direction from real TX state so we don't double-start
            // when MainScreen already keyed the mic (notificationPttActive alone
            // used to desync from coordinator / hardware paths).
            val actuallyTx = try {
                SassyTalkNative.isPttActive() || notificationPttActive
            } catch (_: Exception) {
                notificationPttActive
            }
            if (actuallyTx) {
                if (coord != null) coord.onPttReleased() else SassyTalkNative.pttStop()
                notificationPttActive = false
                updateNotification("Radio standby")
            } else {
                if (!SassyTalkNative.isEncrypted()) {
                    updateNotification("Authenticate via QR first")
                    return
                }
                val started = if (coord != null) {
                    coord.onPttPressed()
                } else {
                    SassyTalkNative.pttStart()
                    SassyTalkNative.isPttActive()
                }
                if (!started) {
                    notificationPttActive = false
                    updateNotification("Radio standby — no peers / not encrypted")
                    return
                }
                notificationPttActive = true
                updateNotification("Transmitting…")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Notification PTT toggle failed: ${e.message}")
            notificationPttActive = false
            updateNotification("Radio standby")
        }
    }

    // ── BLE + RFCOMM init ──

    /**
     * Runtime Bluetooth permission check. BT permissions are OPTIONAL as of
     * v3.1.6 (denying them must not block the app), so this can no longer be
     * assumed granted: starting GATT/RFCOMM without BLUETOOTH_CONNECT/SCAN/
     * ADVERTISE throws SecurityException on Android 12+.
     */
    private fun hasBtPermissions(): Boolean {
        fun granted(p: String) =
            androidx.core.content.ContextCompat.checkSelfPermission(this, p) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(android.Manifest.permission.BLUETOOTH_CONNECT) &&
                granted(android.Manifest.permission.BLUETOOTH_SCAN) &&
                granted(android.Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            // Pre-12: CONNECT/ADMIN are install-time; BLE scanning legally
            // requires location permission or startScan returns nothing.
            granted(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    /**
     * Initialize BLE signaling + RFCOMM transport.
     * Call after SassyTalkNative.init() succeeds.
     *
     * @return true when the BT stack (and PttCoordinator) is up — either from
     *   this call or a previous one. false when skipped (locked, BT off, or
     *   permissions missing); safe to call again once conditions change, and
     *   callers MUST treat false as "IP-only mode", not an error.
     */
    @android.annotation.SuppressLint("MissingPermission")
    // Synchronized with shutdownBleTransport: the UI (two places) and
    // resumeRadio can all call this at once, and the check-then-set below
    // would otherwise start a second GATT server and RFCOMM listener.
    @Synchronized
    fun initBleTransport(): Boolean {
        if (destroyed) return false
        if (!com.sassyconsulting.sassytalkie.license.TrialGate.mayUseRadio(this)) {
            Log.i(TAG, "initBleTransport: not entitled — refusing to start BLE/RFCOMM")
            return false
        }
        if (bleInitialized) {
            return true
        }
        if (!hasBtPermissions()) {
            Log.w(TAG, "initBleTransport: Bluetooth permissions not granted — IP-only mode")
            return false
        }

        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth not available or not enabled")
            return false
        }

        val ble = BleSignalingService(this, adapter)
        val bt = BluetoothTransport(this)
        val coord = pttCoordinator ?: PttCoordinator().also {
            pttCoordinator = it
            it.presenceSensor = PresenceSensor(applicationContext)
            wireCoordinatorCallbacks(it)
        }

        return try {
            // Listener first, offer wiring second, discoverability last.
            // The old order advertised before the L2CAP listener existed, so
            // a fast peer read psm=0 and permanently downgraded to RFCOMM
            // dialling a BLE random address. startAcceptThread opens the
            // L2CAP listener synchronously, so the published offer is real
            // before anyone can read it; advertising additionally waits for
            // the GATT service to be added (see BleSignalingService).
            bt.startAcceptThread()

            bleSignaling = ble
            btTransport = bt
            coord.attachBluetooth(ble, bt)

            ble.startServer()
            ble.startAdvertising()
            ble.startScanning()

            // Wire BT transport reference so SassyTalkNative.pttStart() can start TX pump
            SassyTalkNative.bluetoothTransport = bt

            Log.i(TAG, "BLE + RFCOMM transport initialized")
            bleInitialized = true
            true
        } catch (e: SecurityException) {
            // Permission revoked mid-flight or OEM quirk — tear down the
            // half-started stack and stay in IP-only mode.
            Log.e(TAG, "initBleTransport: SecurityException — ${e.message}")
            try { coord.attachBluetooth(null, null) } catch (_: Exception) {}
            try { bt.shutdown() } catch (_: Exception) {}
            try { ble.shutdown() } catch (_: Exception) {}
            false
        }
    }

    @Synchronized
    private fun shutdownBleTransport() {
        pttCoordinator?.forceStop("bluetooth-teardown")
        pttCoordinator?.attachBluetooth(null, null)
        btTransport?.shutdown()
        bleSignaling?.shutdown()

        SassyTalkNative.bluetoothTransport = null
        btTransport = null
        bleSignaling = null
        bleInitialized = false

        Log.i(TAG, "BLE + RFCOMM transport shut down")
    }

    private fun wireCoordinatorCallbacks(coord: PttCoordinator) {
        coord.selfPeerId = InstallId.get(this)
        coord.onRadioActivity = {
            lastActivityMs = System.currentTimeMillis()
            renewActivityWakeLock()
        }
        coord.onTxStateChanged = { active ->
            // PttCoordinator may call this off the main thread; hop to main so
            // focus/route state has a single writer (see noteInboundRx).
            serviceScope.launch(Dispatchers.Main.immediate) {
                txRouteActive = active
                updateRouteKeeper()
                if (active) {
                    // Pin BT headset mic before native pttStart (READY_ACK
                    // wait gives SCO time to connect); no-op without headset.
                    engageHeadsetMic()
                    requestRadioAudioFocus()
                } else if (!rxRouteActive) {
                    abandonRadioAudioFocus()
                    scheduleHeadsetMicRelease()
                }
            }
        }
        coord.onEmergencyAudit = { event, detail ->
            emergencyAuditStore.selfActive = when (event) {
                "self_raised", "self_raised_pending" -> true
                "self_cleared" -> false
                else -> emergencyAuditStore.selfActive
            }
            emergencyAuditStore.append(event, detail)
        }
    }

    // ── Cohort participant snapshotter ──

    private fun startCohortSnapshotter() {
        if (cohortSnapshotJob?.isActive == true) return
        cohortSnapshotJob = serviceScope.launch {
            while (isActive) {
                try {
                    // Cheapest possible early-out first. Without a session
                    // there is no cohort to snapshot, yet this still crossed
                    // JNI for the full user list every 30s for the entire
                    // service lifetime — including the whole time the app sits
                    // on the auth screen or idles unpaired.
                    if (!SassyTalkNative.isAuthenticated()) {
                        delay(30_000)
                        continue
                    }
                    val users = SassyTalkNative.getUsers()
                    if (users.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        for (u in users) {
                            val o = org.json.JSONObject()
                            o.put("id", u.id)
                            o.put("name", u.name)
                            arr.put(o)
                        }
                        val payload = arr.toString()
                        for (ch in 1..8) {
                            val cid = SassyTalkNative.getActiveCohortId(ch)
                            if (cid.isNotEmpty()) {
                                SassyTalkNative.snapshotCohortParticipants(ch, payload)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "cohort snapshot failed: ${e.message}")
                }
                delay(30_000)
            }
        }
    }

    private fun stopCohortSnapshotter() {
        cohortSnapshotJob?.cancel()
        cohortSnapshotJob = null
    }

    // ── AudioTelemetry network bridge ──
    //
    // The new debug overlay (com.sassyconsulting.sassytalkie.debug.DebugOverlay)
    // surfaces transport state in its NET section. The Rust pipeline owns the
    // canonical transport, so we poll SassyTalkNative once per second and push
    // into the telemetry singleton. Cheap (a few JNI string calls); only runs
    // for service lifetime. If/when PttAudioPipeline takes over capture, this
    // keeps working unchanged.

    private fun startTelemetryBridgeIfNeeded() {
        serviceScope.launch {
            com.sassyconsulting.sassytalkie.debug.DiagnosticsPrefs.overlayEnabled.collect { on ->
                val want = on || BuildConfig.DEBUG
                if (want) startTelemetryBridge() else stopTelemetryBridge()
            }
        }
    }

    private fun startTelemetryBridge() {
        if (telemetryBridgeJob?.isActive == true) return
        telemetryBridgeJob = serviceScope.launch {
            while (isActive) {
                try {
                    val path = SassyTalkNative.getTransportName().ifBlank { "offline" }
                    val kotlinWs = pttCoordinator?.cellularClient?.isConnected() == true
                    val nativeLive = try { SassyTalkNative.hasLiveAudioPath() } catch (_: Throwable) { false }
                    val cellState = try {
                        com.sassyconsulting.sassytalkie.debug.DiagnosticsCollector
                            .parseCellularStats(SassyTalkNative.cellularGetStats()).state
                    } catch (_: Throwable) { "" }
                    val wsState = RelayConnectionState.telemetryWsState(kotlinWs, cellState, nativeLive)
                    val nowMs = System.currentTimeMillis()
                    val liv = pttCoordinator?.liveness
                    val peerSet = liv?.peerIds().orEmpty()
                    var bestRtt: Int? = null
                    var freshestHbAgo: Long? = null
                    for (pid in peerSet) {
                        val r = liv?.rttMs(pid) ?: -1
                        if (r in 1..9_999) {
                            bestRtt = minOf(bestRtt ?: r, r)
                        }
                        val heard = liv?.lastHeardMs(pid) ?: 0L
                        if (heard > 0L) {
                            val ago = (nowMs - heard).coerceAtLeast(0L)
                            freshestHbAgo = minOf(freshestHbAgo ?: ago, ago)
                        }
                    }
                    AudioTelemetry.updateNetwork(
                        path = path,
                        wsState = wsState,
                        rttMs = bestRtt,
                        hbAgoMs = freshestHbAgo,
                    )
                    com.sassyconsulting.sassytalkie.debug.DiagnosticsCollector
                        .pushLiveTelemetry(this@WalkieService)
                    AudioTelemetry.tickPerSecond()
                    // MUST follow tickPerSecond: that call rolls the Kotlin-side
                    // counters (which nothing feeds, since capture lives in Rust)
                    // and would zero these back out if it ran second.
                    pushNativeTelemetry()
                } catch (_: Throwable) { /* native not yet initialized */ }
                delay(1_000)
            }
        }
    }

    // Previous cumulative native counters, for per-second deltas. The loop
    // runs at 1 Hz so a delta IS a rate.
    private var prevCapturedFrames = 0L
    private var prevEncodedFrames = 0L
    private var prevEncodedBytes = 0L

    /**
     * Feed the diagnostics panel's CAPTURE / CODEC sections and the AEAD
     * outcome counters from the native snapshot.
     *
     * Those sections were fed only by the Kotlin `PttAudioPipeline`, which is
     * never constructed — capture, codec and crypto all run in Rust, so the
     * panel could never show anything but boot defaults no matter what the
     * radio was doing. This is the missing producer.
     */
    private var diagLogTick = 0

    private fun pushNativeTelemetry() {
        val json = SassyTalkNative.diagSnapshot() ?: return

        // Emit the raw snapshot to logcat every ~2s so scripts/relay-diag.sh
        // can read both ends of a transfer over adb without the app needing an
        // exported broadcast receiver — that would be a standing surface
        // leaking the room id to any app on the device, for a debugging
        // convenience. This path is already gated on diagnostics being
        // enabled, so it costs nothing in a normal release install. The line
        // carries only the first 8 characters of the room id.
        if (++diagLogTick % 2 == 0) {
            Log.i(
                "SassyDiag",
                com.sassyconsulting.sassytalkie.debug.DiagnosticsCollector.redactRoomForLog(json),
            )
        }

        try {
            val root = org.json.JSONObject(json)
            val counters = root.optJSONObject("counters") ?: return

            counters.optJSONObject("capture")?.let { cap ->
                val frames = cap.optLong("frames", 0)
                val codec = counters.optJSONObject("codec")
                val encFrames = codec?.optLong("frames_encoded", 0) ?: 0
                val encBytes = codec?.optLong("encoded_bytes", 0) ?: 0

                // First pass after a reset/restart would report the whole
                // cumulative total as one second's worth — clamp to 0.
                val dCap = (frames - prevCapturedFrames).coerceAtLeast(0)
                val dEnc = (encFrames - prevEncodedFrames).coerceAtLeast(0)
                val dBytes = (encBytes - prevEncodedBytes).coerceAtLeast(0)
                prevCapturedFrames = frames
                prevEncodedFrames = encFrames
                prevEncodedBytes = encBytes

                AudioTelemetry.updateFromNative(
                    dbfs = cap.optDouble("last_dbfs", -120.0).toFloat(),
                    capturedPerSec = dCap,
                    encodedPerSec = dEnc,
                    encodedBytesPerSec = dBytes,
                )
            }

            counters.optJSONObject("crypto_rx")?.let { rx ->
                AudioTelemetry.updateCryptoRx(
                    ok = rx.optLong("ok", 0),
                    fail = rx.optLong("fail", 0),
                    noSession = rx.optLong("no_session", 0),
                    replay = rx.optLong("replay", 0),
                    okPct = rx.optDouble("ok_pct", -1.0).toFloat(),
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "native telemetry parse failed: ${t.message}")
        }
    }

    private fun stopTelemetryBridge() {
        telemetryBridgeJob?.cancel()
        telemetryBridgeJob = null
    }

    // ── Multicast lock ──

    /**
     * Acquire the WiFi MulticastLock. Must be called BEFORE joining multicast.
     * Without this, the WiFi driver silently drops all multicast/broadcast UDP
     * packets on most Android devices.
     */
    // Own monitor, not @Synchronized: the service's monitor is held by
    // initBleTransport/shutdownBleTransport, which can take a while.
    private val multicastGuard = Any()

    fun acquireMulticastLock(): Unit = synchronized(multicastGuard) {
        if (multicastLock?.isHeld == true) return

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifiManager.createMulticastLock("SassyTalkie-Multicast").apply {
            setReferenceCounted(false)
            acquire()
        }
        Log.i(TAG, "MulticastLock acquired")
        // MulticastLock alone is enough for LAN RX while idle. CPU WakeLock is
        // activity-scoped (PTT / recent RX) — see [renewActivityWakeLock].
        updateNotification("Radio active")
    }

    /**
     * Release the MulticastLock. Call when disconnecting or when the user
     * leaves the walkie-talkie screen.
     */
    fun releaseMulticastLock(): Unit = synchronized(multicastGuard) {
        multicastLock?.let {
            if (it.isHeld) {
                it.release()
                Log.i(TAG, "MulticastLock released")
            }
        }
        multicastLock = null
        releaseWakeLock()
        updateNotification("Radio standby")
    }

    fun isMulticastLockHeld(): Boolean = multicastLock?.isHeld == true

    // ── Wake lock ──

    /**
     * Short PARTIAL_WAKE_LOCK renewal for active radio work (PTT or recent RX).
     * Not tied to MulticastLock lifetime — avoids holding CPU awake for hours
     * on an idle WiFi session. Throttle is 5s so background RX can keep the
     * CPU warm without waking every Opus frame.
     */
    fun renewActivityWakeLock() {
        val now = System.currentTimeMillis()
        if (wakeLock?.isHeld == true && now - lastWakeRenewMs < 5_000L) return
        lastWakeRenewMs = now
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SassyTalkie::RadioWake",
            ).apply { setReferenceCounted(false) }
        }
        try {
            // 3 minutes; callers renew while talking / receiving.
            wakeLock?.acquire(3 * 60 * 1000L)
            Log.d(TAG, "Activity WakeLock renewed (3m)")
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock acquire failed: ${t.message}")
        }
    }

    /**
     * Called when a peer starts talking — engages focus + starts a "stay
     * hot" window so back-to-back bursts don't pay the focus/comm-mode
     * setup cost on every "yeah"/"copy".
     *
     * Stay-hot window: [RX_STAY_HOT_MS]. Longer than a natural pause between
     * quick replies (~2s), shorter than a break in conversation, so the
     * phone-line-busy signal doesn't linger longer than the user expects.
     *
     * WakeLock: refreshed here too; its own 3-minute timeout backstops us.
     *
     * Threading: main thread only. Audio-focus and route state (hasAudioFocus,
     * audioFocusRequest, rxRouteActive, rxWakeHoldJob) are also written by the
     * focus-change listener (main) and onTxStateChanged. When this and the
     * stay-hot timer ran on Dispatchers.Default, a timer already past its
     * delay could not be cancelled and would abandon focus and clear
     * rxRouteActive right after a new burst set them, so a quick reply played
     * without focus or route keeping. One thread makes cancel() effective.
     */
    fun noteInboundRx() {
        renewActivityWakeLock()
        rxRouteActive = true
        updateRouteKeeper()
        engageHeadsetMic()
        if (!hasAudioFocus) requestRadioAudioFocus()
        try { SassyTalkNative.reassertRxRoute() } catch (_: Throwable) {}
        rxWakeHoldJob?.cancel()
        rxWakeHoldJob = serviceScope.launch(Dispatchers.Main.immediate) {
            // incomingAudio only flips true at speech start, so this runs once
            // per burst, not per frame. Hold focus and route while the peer is
            // talking or a received clip is playing (whole-clip playback starts
            // after the transmission ends), and release RX_STAY_HOT_MS after
            // both stop. A fixed 5 s timer dropped them mid-sentence. The cap
            // (receive + play back the longest allowed transmission) covers a
            // flag left set by a stream that stopped mid-word.
            var heldMs = 0L
            var idleMs = 0L
            while (idleMs < RX_STAY_HOT_MS && heldMs < 2 * TxSafetyPolicy.MAX_MAX_TX_MS) {
                delay(250L)
                heldMs += 250L
                val busy = TranscriptionBridge.incomingAudio.value ||
                    SassyTalkNative.isRxPlaybackActive()
                idleMs = if (busy) 0L else idleMs + 250L
            }
            // Silence ended the burst — release focus so the volume rocker
            // stops adjusting STREAM_VOICE_CALL and the OS considers the
            // phone line free again (conference-call add-line, incoming
            // ring routing, etc. all depend on this).
            abandonRadioAudioFocus()
            rxRouteActive = false
            updateRouteKeeper()
            if (!txRouteActive) releaseHeadsetMic()
        }
    }

    private fun releaseWakeLock() {
        rxWakeHoldJob?.cancel()
        rxWakeHoldJob = null
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.i(TAG, "WakeLock released")
            }
        }
        wakeLock = null
    }

    private fun requestRadioAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener)
                    .build()
                audioFocusRequest = req
                val result = am.requestAudioFocus(req)
                hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                val result = am.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN,
                )
                hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            if (hasAudioFocus) {
                try { SassyTalkNative.reassertRxRoute() } catch (_: Throwable) {}
            }
            Log.i(TAG, "AudioFocus requested granted=$hasAudioFocus")
        } catch (t: Throwable) {
            Log.w(TAG, "AudioFocus request failed: ${t.message}")
        }
    }

    private fun abandonRadioAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(audioFocusChangeListener)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AudioFocus abandon failed: ${t.message}")
        }
        audioFocusRequest = null
        hasAudioFocus = false
    }

    private fun startInboundAudioWatch() {
        if (inboundAudioWatchJob?.isActive == true) return
        // Main thread: noteInboundRx shares audio-focus state with the focus
        // listener and the stay-hot timer (see noteInboundRx).
        inboundAudioWatchJob = serviceScope.launch(Dispatchers.Main.immediate) {
            TranscriptionBridge.incomingAudio.collectLatest { incoming ->
                if (incoming) noteInboundRx()
            }
        }
    }

    private fun stopInboundAudioWatch() {
        inboundAudioWatchJob?.cancel()
        inboundAudioWatchJob = null
    }

    private fun startRxAudioRouteKeeper() {
        if (rxRouteKeeper != null) return
        rxRouteKeeper = RxAudioRouteKeeper(this)
        updateRouteKeeper()
    }

    private fun stopRxAudioRouteKeeper() {
        releaseHeadsetMic()
        rxRouteKeeper?.stop()
        rxRouteKeeper = null
        rxRouteActive = false
        txRouteActive = false
    }

    /** Burst-scoped BT headset mic: engage on TX/RX, release after the
     *  same ~5s tail as RX stay-hot so back-to-back replies keep the
     *  headset, then the line is free. Main thread only. */
    private fun engageHeadsetMic() {
        headsetMicReleaseJob?.cancel()
        headsetMicReleaseJob = null
        if (headsetMicRouter == null) headsetMicRouter = HeadsetMicRouter(this)
        headsetMicRouter?.engage()
    }

    private fun scheduleHeadsetMicRelease() {
        headsetMicReleaseJob?.cancel()
        headsetMicReleaseJob = serviceScope.launch(Dispatchers.Main.immediate) {
            delay(RX_STAY_HOT_MS)
            if (!txRouteActive && !rxRouteActive) releaseHeadsetMic()
        }
    }

    private fun releaseHeadsetMic() {
        headsetMicReleaseJob?.cancel()
        headsetMicReleaseJob = null
        headsetMicRouter?.release()
    }

    private fun updateRouteKeeper() {
        rxRouteKeeper?.setActive(rxRouteActive || txRouteActive)
    }

    private fun registerProcessLifecycleForJitter() {
        if (processLifecycleObserver != null) return
        val prefs = getSharedPreferences("sassy_settings", MODE_PRIVATE)
        foregroundJitterFrames = prefs.getInt("jitter_prebuffer_frames", 5).coerceIn(1, 12)
        val observer = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                // App backgrounded — thicken jitter buffer so delayed packet
                // delivery under Doze doesn't underrun the loudspeaker.
                if (backgroundJitterApplied) return
                val bumped = maxOf(foregroundJitterFrames, 8)
                try {
                    SassyTalkNative.setJitterPrebufferFrames(bumped)
                    backgroundJitterApplied = true
                    Log.i(TAG, "Background jitter prebuffer → $bumped frames")
                } catch (t: Throwable) {
                    Log.w(TAG, "Background jitter bump failed: ${t.message}")
                }
            }

            override fun onStart(owner: LifecycleOwner) {
                if (!backgroundJitterApplied) return
                try {
                    SassyTalkNative.setJitterPrebufferFrames(foregroundJitterFrames)
                    backgroundJitterApplied = false
                    Log.i(TAG, "Foreground jitter prebuffer restored → $foregroundJitterFrames")
                } catch (t: Throwable) {
                    Log.w(TAG, "Foreground jitter restore failed: ${t.message}")
                }
            }
        }
        processLifecycleObserver = observer
        ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
    }

    private fun unregisterProcessLifecycleForJitter() {
        processLifecycleObserver?.let {
            try {
                ProcessLifecycleOwner.get().lifecycle.removeObserver(it)
            } catch (_: Throwable) {}
        }
        processLifecycleObserver = null
        if (backgroundJitterApplied) {
            try {
                SassyTalkNative.setJitterPrebufferFrames(foregroundJitterFrames)
            } catch (_: Throwable) {}
            backgroundJitterApplied = false
        }
    }

    // ── Notification ──

    /**
     * Incoming SOS / man-down must reach the user wherever they are: another
     * tab, PiP, backgrounded, or screen off. The in-app banner only exists
     * while MainScreen is composed, so the service raises a high-importance
     * alarm-class notification per active peer emergency and cancels it on
     * stand-down.
     */
    private fun observePeerEmergencies(coord: PttCoordinator) {
        serviceScope.launch {
            var shown = emptySet<String>()
            coord.peerEmergencies.collect { active ->
                val nm = getSystemService(NotificationManager::class.java) ?: return@collect
                for (sender in shown - active.keys) {
                    nm.cancel(EMERGENCY_NOTIFICATION_TAG, sender.hashCode())
                }
                for ((sender, e) in active) {
                    if (sender in shown) continue
                    try {
                        nm.notify(EMERGENCY_NOTIFICATION_TAG, sender.hashCode(), buildEmergencyNotification(sender, e))
                    } catch (t: SecurityException) {
                        Log.w(TAG, "Emergency notification blocked: ${t.message}")
                    }
                }
                shown = active.keys
            }
        }
    }

    private fun buildEmergencyNotification(sender: String, e: PttCoordinator.PeerEmergency): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 2, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val what = if (e.kind == "mandown") "MAN DOWN" else "SOS"
        val body = buildString {
            append("$sender raised an emergency.")
            if (e.note != null) append(" \"${e.note}\"")
            if (e.lat != null && e.lon != null) append(" Location attached.")
            if (!e.sealed) append(" (Unverified sender)")
        }
        return NotificationCompat.Builder(this, EMERGENCY_CHANNEL_ID)
            .setContentTitle("$what — $sender")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(pi)
            .setAutoCancel(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // Lock screen shows that an emergency exists, not who or where.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(this, EMERGENCY_CHANNEL_ID)
                    .setContentTitle("Sassy-Talk emergency")
                    .setContentText("A teammate raised an emergency")
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .build()
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val emergency = NotificationChannel(
                EMERGENCY_CHANNEL_ID,
                "Emergencies from your team",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "SOS and man-down alerts from people on your channel"
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
                setSound(
                    android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM),
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setBypassDnd(true)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(emergency)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Sassy-Talk Radio",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Keeps the walkie-talkie radio active"
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                // No sound for ongoing updates — only visual presence
                setSound(null, null)
                enableVibration(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private var translationNotifJob: kotlinx.coroutines.Job? = null
    @Volatile private var lastNotificationStatus: String = "Radio standby"

    private fun startTranslationNotificationBridge() {
        if (translationNotifJob != null) return
        translationNotifJob = serviceScope.launch {
            var lastPushed = ""
            // Collapse rapid partial hypotheses before touching the shade.
            com.sassyconsulting.sassytalkie.translate.LiveTranslationBridge.translation
                .debounce(450L)
                .collect { translated ->
                    val bridge = com.sassyconsulting.sassytalkie.translate.LiveTranslationBridge
                    if (!bridge.enabled.value) return@collect
                    val line = translated.trim()
                    if (line.isEmpty() || line == lastPushed) return@collect
                    lastPushed = line
                    updateNotification(lastNotificationStatus)
                }
        }
    }

    private fun stopTranslationNotificationBridge() {
        translationNotifJob?.cancel()
        translationNotifJob = null
    }

    private fun buildNotification(status: String, showPttAction: Boolean = false): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = status

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sassy-Talk")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("Sassy-Talk")
                    .setContentText("Radio active")
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
            )
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .setNumber(1)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)

        // Quick-send PTT action — toggles transmit directly from the shade so
        // the user never has to reopen the app. State is local to the
        // notification's tap cycle and reflected in the label/icon.
        if (showPttAction) {
            val toggleIntent = Intent(ACTION_TOGGLE_PTT).setPackage(packageName)
            val togglePendingIntent = PendingIntent.getBroadcast(
                this, 2, toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val toggleLabel = if (notificationPttActive) "Stop" else "Push to talk"
            builder.addAction(
                android.R.drawable.ic_btn_speak_now,
                toggleLabel,
                togglePendingIntent
            )
        }

        // Legacy "Open PTT" action — kept behind the existing preference for
        // users who explicitly want the in-app PTT experience from lock screen.
        if (showPttAction) {
            val pttIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("ptt_from_notification", true)
            }
            val pttPendingIntent = PendingIntent.getActivity(
                this, 1, pttIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_btn_speak_now,
                "Open PTT",
                pttPendingIntent
            )
        }

        return builder.build()
    }

    fun updateNotification(status: String) {
        // A late call from the connection manager on a destroyed service would
        // post a notification nothing ever removes.
        if (destroyed) return
        lastNotificationStatus = status
        val lockScreenPtt = try {
            ManagedConfig.lockScreenPttActionsAllowed(this)
        } catch (_: Exception) { false }

        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(status, showPttAction = lockScreenPtt))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update notification: ${e.message}")
        }
    }

    fun auditStore(): EmergencyAuditStore = emergencyAuditStore

    fun wipeSession(source: String = "in_app") {
        SessionWipe.wipe(this, source, emergencyAuditStore)
    }

    private fun startIdleWatchdog() {
        serviceScope.launch {
            while (isActive) {
                val timeout = try {
                    ManagedConfig.sessionIdleTimeoutMs(this@WalkieService)
                } catch (_: Throwable) {
                    0L
                }
                // Never wipe the session key during an emergency (sent or
                // received): the beacon needs it to stay sealed and peers
                // need the room to hear the responder.
                val emergency = pttCoordinator?.let {
                    it.selfEmergencyActive.value || it.peerEmergencies.value.isNotEmpty()
                } ?: false
                if (emergency) lastActivityMs = System.currentTimeMillis()
                if (timeout > 0L && System.currentTimeMillis() - lastActivityMs > timeout) {
                    Log.i(TAG, "Session idle timeout — wiping keys")
                    SessionWipe.wipe(this@WalkieService, "idle_timeout", emergencyAuditStore)
                    lastActivityMs = System.currentTimeMillis()
                }
                delay(30_000)
            }
        }
    }
}
