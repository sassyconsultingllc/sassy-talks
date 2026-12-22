// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-4O33K647FYAN
package com.sassyconsulting.sassytalkie.debug

import android.content.Context
import com.sassyconsulting.sassytalkie.CellularWebSocketClient
import com.sassyconsulting.sassytalkie.RelayConnectionState
import com.sassyconsulting.sassytalkie.SassyTalkNative
import com.sassyconsulting.sassytalkie.WalkieService
import org.json.JSONObject

/**
 * One-shot diagnostic snapshot for Settings → Copy, and live overlay polling.
 * Never includes session keys or encrypted payloads.
 */
object DiagnosticsCollector {

    private val ROOM_FIELD = Regex("\"room\":\"([^\"]*)\"")
    private val ROOM_ID_FIELDS = Regex("\"(room|session_id|room_id)\"(\\s*):(\\s*)\"([^\"]*)\"")

    /** First 8 characters of a relay room id: identifies, cannot join. */
    fun roomPrefix(id: String?): String = id.orEmpty().take(8)

    /**
     * Whether the native relay room (redacted: a prefix, possibly ending in an
     * ellipsis) belongs to [sessionId]. null when either side is unknown.
     */
    fun roomsMatch(sessionId: String?, redactedCellRoom: String): Boolean? {
        val shown = redactedCellRoom.removeSuffix("\u2026")
        if (sessionId.isNullOrEmpty() || shown.isEmpty()) return null
        return sessionId.startsWith(shown)
    }

    /**
     * Redacts every room/session id in a JSON blob destined for the
     * user-shareable dump (ANDROID-UI-004). The full id is the relay join
     * capability; the dump is labelled safe to paste into support threads.
     */
    fun redactRoomIds(json: String): String =
        ROOM_ID_FIELDS.replace(json) { m ->
            val (key, s1, s2, value) = m.destructured
            "\"$key\"$s1:$s2\"${roomPrefix(value)}\""
        }

    /**
     * A diagnostics snapshot as it may be written to logcat. The room id is
     * the relay capability, so only its first 8 characters are kept: enough to
     * check that two devices are in the same room, not enough to join it.
     */
    fun redactRoomForLog(json: String): String =
        ROOM_FIELD.replace(json) { "\"room\":\"${it.groupValues[1].take(8)}\"" }

    data class CellularStats(
        val state: String = "",
        val room: String = "",
        val sent: Long = 0,
        val received: Long = 0,
        val inboundQueue: Int = 0,
        val outboundQueue: Int = 0,
        val dropped: Long = 0,
    )

    fun parseCellularStats(json: String): CellularStats {
        return try {
            val o = JSONObject(json)
            CellularStats(
                state = o.optString("state", ""),
                room = o.optString("room", ""),
                sent = o.optLong("sent", 0),
                received = o.optLong("received", 0),
                inboundQueue = o.optInt("inbound_queue", 0),
                outboundQueue = o.optInt("outbound_queue", 0),
                dropped = o.optLong("dropped_inbound_overflow", 0) +
                    o.optLong("dropped_outbound_overflow", 0) +
                    o.optLong("dropped_oversize", 0),
            )
        } catch (_: Throwable) {
            CellularStats()
        }
    }

    fun pushLiveTelemetry(walkieService: WalkieService?) {
        if (!SassyTalkNative.isInitialized()) return
        try {
            // Native cellular stats carry only a redacted room prefix; match it
            // against the full session id and display prefixes on both sides.
            val sessionId = SassyTalkNative.getSessionId()
            val sessionRoom = roomPrefix(sessionId)
            val cell = parseCellularStats(SassyTalkNative.cellularGetStats())
            val kotlinWs = walkieService?.pttCoordinator?.cellularClient?.isConnected() == true
            val nativeLive = try { SassyTalkNative.hasLiveAudioPath() } catch (_: Throwable) { false }
            val wsOk = RelayConnectionState.isLive(kotlinWs, cell.state, nativeLive)
            val peers = walkieService?.pttCoordinator?.peerIds?.value?.size ?: 0
            val users = try { SassyTalkNative.getUsers().size } catch (_: Throwable) { 0 }
            val channel = try { SassyTalkNative.getChannel() } catch (_: Throwable) { 0 }
            val roomMatch = roomsMatch(sessionId, cell.room) != false
            val jitterFrames = try {
                SassyTalkNative.getJitterPrebufferFrames()
            } catch (_: Throwable) { 0 }
            val wsDrops = try {
                CellularWebSocketClient.cumulativeSendDrops
            } catch (_: Throwable) { 0L }

            // Adaptive jitter: piggyback on the cache-status JSON so we don't
            // need a second JNI round-trip.
            var adaptiveExtra = 0
            var effectiveFrames = jitterFrames
            var ewmaMs = 0f
            try {
                val cacheJson = SassyTalkNative.getCacheStatus()
                if (cacheJson != null) {
                    adaptiveExtra = cacheJson.optInt("jitter_adaptive_extra", 0)
                    effectiveFrames = cacheJson.optInt("jitter_effective_frames", jitterFrames)
                    ewmaMs = cacheJson.optDouble("jitter_ewma_ms", 0.0).toFloat()
                }
            } catch (_: Throwable) { /* native not ready or older core */ }

            AudioTelemetry.updateRelay(
                relayRoom = sessionRoom.ifEmpty { roomPrefix(cell.room) },
                cellularState = cell.state,
                wsRelayConnected = wsOk,
                sent = cell.sent,
                received = cell.received,
                inboundQ = cell.inboundQueue,
                outboundQ = cell.outboundQueue,
                dropped = cell.dropped,
                activeChannel = channel,
                peerCount = peers,
                usersInRegistry = users,
                roomMatch = roomMatch,
                wsSendDrops = wsDrops,
                jitterPrebufferFrames = jitterFrames,
                jitterAdaptiveExtra = adaptiveExtra,
                jitterEffectiveFrames = effectiveFrames,
                jitterEwmaMs = ewmaMs,
            )
        } catch (_: Throwable) { /* native not ready */ }
    }

    fun buildTextDump(context: Context, walkieService: WalkieService? = null): String {
        val sb = StringBuilder()
        fun line(k: String, v: Any?) { sb.append(String.format("%-22s : %s%n", k, v)) }

        val prefs = context.getSharedPreferences("sassy_settings", Context.MODE_PRIVATE)
        val sessionId = try { SassyTalkNative.getSessionId() } catch (_: Throwable) { null }
        val sessionRoom = sessionId?.let(::roomPrefix)
        val cell = parseCellularStats(
            try { SassyTalkNative.cellularGetStats() } catch (_: Throwable) { "{}" },
        )
        val kotlinWs = walkieService?.pttCoordinator?.cellularClient?.isConnected() == true
        val nativeLive = try { SassyTalkNative.hasLiveAudioPath() } catch (_: Throwable) { false }
        val wsOk = RelayConnectionState.isLive(kotlinWs, cell.state, nativeLive)

        line("App", "SassyTalkie")
        line("versionName", com.sassyconsulting.sassytalkie.BuildConfig.VERSION_NAME)
        line("versionCode", com.sassyconsulting.sassytalkie.BuildConfig.VERSION_CODE)
        line("buildType", com.sassyconsulting.sassytalkie.BuildConfig.BUILD_TYPE)
        line("Device", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        line("Android", "${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")

        line("---", "--- Audio path ---")
        line("Native init", try { SassyTalkNative.isInitialized() } catch (_: Throwable) { false })
        line("Authenticated", try { SassyTalkNative.isAuthenticated() } catch (_: Throwable) { false })
        line("Encrypted", try { SassyTalkNative.isEncrypted() } catch (_: Throwable) { false })
        line("Transport", try { SassyTalkNative.getTransportName() } catch (_: Throwable) { "?" })
        line("Channel", try { SassyTalkNative.getChannel() } catch (_: Throwable) { "?" })
        line("WiFi pref", prefs.getBoolean("enable_wifi_multicast", true))
        line("Relay pref", prefs.getBoolean("enable_cloudflare_relay", true))

        line("---", "--- Relay room ---")
        line("session_id", sessionRoom ?: "(none)")
        line("cellular room", roomPrefix(cell.room).ifEmpty { "(none)" })
        line("room match", when (roomsMatch(sessionId, cell.room)) {
            null -> "n/a"
            true -> "YES"
            false -> "NO — audio may be on wrong room"
        })
        line("cellular state", cell.state.ifEmpty { "?" })
        line("WS connected", wsOk)
        line("sent / received", "${cell.sent} / ${cell.received}")
        line("in / out queue", "${cell.inboundQueue} / ${cell.outboundQueue}")
        line("dropped packets", cell.dropped)
        line(
            "ctrl clock drops",
            com.sassyconsulting.sassytalkie.AuthenticatedControlCodec.clockSkewRejections.get(),
        )
        line("ws send drops", try { CellularWebSocketClient.cumulativeSendDrops } catch (_: Throwable) { 0 })
        line("jitter prebuffer", try { SassyTalkNative.getJitterPrebufferFrames() } catch (_: Throwable) { "?" })
        line("jitter adaptive", run {
            try {
                val c = SassyTalkNative.getCacheStatus()
                if (c == null) "?" else "+${c.optInt("jitter_adaptive_extra", 0)}f (ewma ${
                    String.format("%.1f", c.optDouble("jitter_ewma_ms", 0.0))
                }ms → eff ${c.optInt("jitter_effective_frames", 0)}f)"
            } catch (_: Throwable) { "?" }
        })
        line("rtt / hb ago", run {
            val liv = walkieService?.pttCoordinator?.liveness
            val now = System.currentTimeMillis()
            val peers = liv?.peerIds().orEmpty()
            val rtt = peers.mapNotNull { id -> liv?.rttMs(id)?.takeIf { it in 1..9999 } }.minOrNull()
            val hb = peers.mapNotNull { id ->
                liv?.lastHeardMs(id)?.takeIf { it > 0 }?.let { now - it }
            }.minOrNull()
            "${rtt?.let { "${it}ms" } ?: "--"} / ${hb?.let { "${it}ms" } ?: "--"}"
        })

        line("---", "--- Peers ---")
        val peers = walkieService?.pttCoordinator?.peerIds?.value?.size
        line("active peers (liveness)", peers ?: "(service not bound)")
        line("users in registry", try { SassyTalkNative.getUsers().size } catch (_: Throwable) { 0 })

        line("---", "--- Session JSON ---")
        sb.append(redactRoomIds(prettyJson(try { SassyTalkNative.getSessionStatus() } catch (_: Throwable) { null })))
            .append('\n')

        line("---", "--- Cache ---")
        sb.append(prettyJson(try { SassyTalkNative.getCacheStatus()?.toString(2) } catch (_: Throwable) { null }))
            .append('\n')

        line("---", "--- Cellular stats JSON ---")
        sb.append(redactRoomIds(prettyJson(try { SassyTalkNative.cellularGetStats() } catch (_: Throwable) { null })))
            .append('\n')

        return sb.toString()
    }

    private fun prettyJson(raw: String?): String {
        if (raw.isNullOrBlank()) return "(empty)"
        return try { JSONObject(raw).toString(2) } catch (_: Throwable) { raw }
    }
}
