// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-2Y5MPMJJDV2K
package com.sassyconsulting.sassytalkie.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import com.sassyconsulting.sassytalkie.SassyTalkNative
import com.sassyconsulting.sassytalkie.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PREFS_SETTINGS = "sassy_settings"
private const val KEY_LOCK_SCREEN_PTT = "lock_screen_ptt"
private const val KEY_MIC_GAIN = "mic_gain"
private const val KEY_SQUELCH_DBFS = "squelch_dbfs"
private const val KEY_ENABLE_WIFI = "enable_wifi_multicast"
private const val KEY_ENABLE_RELAY = "enable_cloudflare_relay"
// v2.7.5 — RX playback + speakerphone + jitter buffer
private const val KEY_RX_GAIN = "rx_gain"
private const val KEY_SPEAKERPHONE = "speakerphone_on"
private const val KEY_JITTER_PREBUFFER = "jitter_prebuffer_frames"
private const val DEFAULT_RX_GAIN = 1.0f
private const val DEFAULT_SPEAKERPHONE = true   // walkie-talkie default = loud speaker
// Matches core DEFAULT_LIVE_JITTER_PREBUFFER_FRAMES (5 = 100 ms). Lower (3)
// and higher (8/12) presets remain available for latency vs smoothness.
private const val DEFAULT_JITTER_PREBUFFER = 5
// When true, 2..=6 overlapping speakers are PCM-mixed in real time on the
// receiver instead of being serialized into the legacy Queue. Lets a small
// group sound like a real conversation (with step-on) instead of a walkie-
// talkie. Off by default — preserves the classic single-speaker-at-a-time
// behavior unless the user opts in.
private const val KEY_ENABLE_MIX_MODE = "enable_mix_mode"
private const val DEFAULT_MIC_GAIN = 1.0f
private const val DEFAULT_SQUELCH_DBFS = 0 // 0 = disabled
// AI noise suppression on the mic TX path (spectral-subtraction Wiener filter).
// Default off — zero cost when disabled.
private const val KEY_NOISE_SUPPRESSION = "noise_suppression"
// Sealed sender — blind the relay's room/peer/device metadata behind per-epoch
// HKDF handles. Default off; coordinated (all peers must enable + share the key).
private const val KEY_SEALED_SENDER = "sealed_sender"
private const val KEY_BATTERY_PROMPT_DISMISSED_AT = "battery_prompt_dismissed_at"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onShowAbout: () -> Unit = {},
    onTransportPrefsChanged: () -> Unit = {},
    walkieService: com.sassyconsulting.sassytalkie.WalkieService? = null,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE) }
    val scrollState = rememberScrollState()
    // v2.7.0 — used by the Diagnostics card's Test Relay button
    val scope = rememberCoroutineScope()

    var lockScreenPtt by remember { mutableStateOf(prefs.getBoolean(KEY_LOCK_SCREEN_PTT, false)) }
    var micGain by remember { mutableFloatStateOf(prefs.getFloat(KEY_MIC_GAIN, DEFAULT_MIC_GAIN)) }
    var squelchDbfs by remember { mutableIntStateOf(prefs.getInt(KEY_SQUELCH_DBFS, DEFAULT_SQUELCH_DBFS)) }
    val squelchOn = squelchDbfs != 0
    var wifiEnabled by remember { mutableStateOf(prefs.getBoolean(KEY_ENABLE_WIFI, true)) }
    var relayEnabled by remember { mutableStateOf(prefs.getBoolean(KEY_ENABLE_RELAY, true)) }
    // v2.7.5 playback state
    var rxGain by remember { mutableFloatStateOf(prefs.getFloat(KEY_RX_GAIN, DEFAULT_RX_GAIN)) }

    // PTT geometry. Defaults come from the same helper the radio screen reads,
    // so "reset" and "first run" cannot drift apart.
    var pttSize by remember { mutableFloatStateOf(prefs.getFloat(KEY_PTT_SIZE, PTT_DEFAULT_SIZE)) }
    var pttWidth by remember { mutableFloatStateOf(prefs.getFloat(KEY_PTT_WIDTH_SCALE, PTT_DEFAULT_WIDTH_SCALE)) }
    var pttRound by remember { mutableFloatStateOf(prefs.getFloat(KEY_PTT_CIRCULARITY, PTT_DEFAULT_CIRCULARITY)) }
    var pttOffX by remember { mutableFloatStateOf(prefs.getFloat(KEY_PTT_OFFSET_X, 0f)) }
    var pttOffY by remember { mutableFloatStateOf(prefs.getFloat(KEY_PTT_OFFSET_Y, 0f)) }
    var speakerphoneOn by remember { mutableStateOf(prefs.getBoolean(KEY_SPEAKERPHONE, DEFAULT_SPEAKERPHONE)) }
    var jitterFrames by remember { mutableIntStateOf(prefs.getInt(KEY_JITTER_PREBUFFER, DEFAULT_JITTER_PREBUFFER)) }
    // Sync mix-mode state from native on first composition so the toggle
    // reflects the actual cache state even after a config change / process
    // restart picked up a stale prefs value.
    var mixModeEnabled by remember {
        mutableStateOf(prefs.getBoolean(KEY_ENABLE_MIX_MODE, false))
    }
    var noiseSuppression by remember { mutableStateOf(prefs.getBoolean(KEY_NOISE_SUPPRESSION, false)) }
    var sealedSender by remember { mutableStateOf(prefs.getBoolean(KEY_SEALED_SENDER, false)) }
    // Battery-optimization exemption: without it, aggressive OEM battery
    // managers kill the radio and this phone is unreachable until reopened.
    fun isBatteryExempt(): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE)
            as? android.os.PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    } catch (_: Throwable) {
        false
    }
    var batteryExempt by remember { mutableStateOf(isBatteryExempt()) }
    var batteryPromptDismissedAt by remember {
        mutableLongStateOf(prefs.getLong(KEY_BATTERY_PROMPT_DISMISSED_AT, 0L))
    }
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                batteryExempt = isBatteryExempt()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        // Apply the persisted preference to native on screen entry — the
        // native side resets to default (off) whenever the audio cache is
        // recreated, so we re-assert here.
        SassyTalkNative.setMixModeEnabled(mixModeEnabled)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Ui.Bg)
    ) {
        ScreenHeader(title = "Settings")

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp)
        ) {
            // Reliability — battery-optimization exemption prompt.
            SettingsCard(title = "Reliability") {
                if (batteryExempt) {
                    Text(
                        text = "Battery optimization is off for Sassy-Talk — " +
                            "the radio can stay reachable in the background.",
                        fontSize = 12.sp,
                        color = TextMuted,
                    )
                } else if (com.sassyconsulting.sassytalkie.BatteryExemptionPolicy.shouldPrompt(
                        isIgnoringBatteryOptimizations = batteryExempt,
                        dismissedAtMs = batteryPromptDismissedAt,
                        nowMs = System.currentTimeMillis(),
                    )
                ) {
                    Text(
                        text = "Some phones kill background apps to save battery. " +
                            "If that happens, peers cannot reach this radio until " +
                            "you reopen Sassy-Talk. Allow unrestricted battery use " +
                            "to stay reachable.",
                        fontSize = 12.sp,
                        color = TextGray,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            try {
                                context.startActivity(
                                    Intent(
                                        android.provider.Settings
                                            .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        android.net.Uri.parse("package:" + context.packageName),
                                    )
                                )
                            } catch (_: Exception) {
                                try {
                                    context.startActivity(
                                        Intent(
                                            android.provider.Settings
                                                .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                                        )
                                    )
                                } catch (_: Exception) { /* no settings activity */ }
                            }
                        }) { Text("Allow unrestricted", fontSize = 12.sp) }
                        TextButton(onClick = {
                            batteryPromptDismissedAt = System.currentTimeMillis()
                            prefs.edit().putLong(
                                KEY_BATTERY_PROMPT_DISMISSED_AT,
                                batteryPromptDismissedAt,
                            ).apply()
                        }) { Text("Not now", fontSize = 12.sp, color = TextMuted) }
                    }
                } else {
                    Text(
                        text = "Battery optimization may stop the radio in the " +
                            "background. You can allow unrestricted use in system " +
                            "battery settings.",
                        fontSize = 12.sp,
                        color = TextMuted,
                    )
                    TextButton(onClick = {
                        try {
                            context.startActivity(
                                Intent(
                                    android.provider.Settings
                                        .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                                )
                            )
                        } catch (_: Exception) { /* no settings activity */ }
                    }) { Text("Open battery settings", fontSize = 12.sp, color = Cyan) }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // PTT Settings
            SettingsCard(title = "Push-to-Talk") {
                SettingsToggle(
                    icon = Icons.Default.LockOpen,
                    title = "Lock Screen PTT",
                    description = "Allow push-to-talk from the lock screen notification",
                    checked = lockScreenPtt,
                    onCheckedChange = { enabled ->
                        lockScreenPtt = enabled
                        prefs.edit().putBoolean(KEY_LOCK_SCREEN_PTT, enabled).apply()
                    }
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // PTT button geometry. A fixed centred circle assumes one grip; in
            // practice the radio gets held left-handed, right-handed, thumbed
            // from the bottom edge, or palmed in a mount. Every dimension is
            // adjustable, and shape is a spectrum rather than a preset list.
            SettingsCard(title = "Talk button") {
                // Presets cover how the radio is actually held; the five
                // geometry sliders stay available under Fine-tune.
                val presets = listOf(
                    Triple("Small", 180f, 1.0f),
                    Triple("Large", PTT_DEFAULT_SIZE, PTT_DEFAULT_WIDTH_SCALE),
                    Triple("Full width", 220f, 1.6f),
                )
                fun applyPreset(size: Float, width: Float) {
                    pttSize = size; pttWidth = width; pttRound = PTT_DEFAULT_CIRCULARITY
                    pttOffX = 0f; pttOffY = 0f
                    prefs.edit()
                        .putFloat(KEY_PTT_SIZE, size)
                        .putFloat(KEY_PTT_WIDTH_SCALE, width)
                        .putFloat(KEY_PTT_CIRCULARITY, PTT_DEFAULT_CIRCULARITY)
                        .putFloat(KEY_PTT_OFFSET_X, 0f)
                        .putFloat(KEY_PTT_OFFSET_Y, 0f)
                        .apply()
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Ui.Bg)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    presets.forEach { (label, size, width) ->
                        val on = pttSize == size && pttWidth == width && pttOffX == 0f && pttOffY == 0f
                        TextButton(
                            onClick = { applyPreset(size, width) },
                            modifier = Modifier.weight(1f).height(40.dp),
                            shape = RoundedCornerShape(9.dp),
                            colors = ButtonDefaults.textButtonColors(
                                containerColor = if (on) Ui.Accent else androidx.compose.ui.graphics.Color.Transparent,
                                contentColor = if (on) Ui.AccentInk else Ui.TextDim,
                            ),
                            contentPadding = PaddingValues(0.dp),
                        ) { Text(label, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal) }
                    }
                }
                var fineTune by remember { mutableStateOf(false) }
                TextButton(onClick = { fineTune = !fineTune }) {
                    Text(if (fineTune) "Hide fine-tune" else "Fine-tune size, shape and position", color = Ui.Accent, fontSize = 13.sp)
                }
                if (fineTune) {
                PttSlider(
                    label = "Size",
                    valueLabel = "${pttSize.toInt()} dp tall",
                    value = pttSize,
                    range = 140f..340f,
                    onChange = { pttSize = it },
                    onCommit = { prefs.edit().putFloat(KEY_PTT_SIZE, pttSize).apply() },
                )
                PttSlider(
                    label = "Width",
                    valueLabel = String.format("%.2fx (%d dp wide)", pttWidth, (pttSize * pttWidth).toInt()),
                    value = pttWidth,
                    range = 0.8f..2.0f,
                    onChange = { pttWidth = it },
                    onCommit = { prefs.edit().putFloat(KEY_PTT_WIDTH_SCALE, pttWidth).apply() },
                )
                PttSlider(
                    label = "Roundness",
                    valueLabel = when {
                        pttRound >= 99f -> "100% — circle / stadium"
                        pttRound <= 1f -> "0% — rectangle"
                        else -> "${pttRound.toInt()}% — rounded rect"
                    },
                    value = pttRound,
                    range = 0f..100f,
                    onChange = { pttRound = it },
                    onCommit = { prefs.edit().putFloat(KEY_PTT_CIRCULARITY, pttRound).apply() },
                )
                PttSlider(
                    label = "Position X",
                    valueLabel = "${pttOffX.toInt()} dp",
                    value = pttOffX,
                    range = -120f..120f,
                    onChange = { pttOffX = it },
                    onCommit = { prefs.edit().putFloat(KEY_PTT_OFFSET_X, pttOffX).apply() },
                )
                PttSlider(
                    label = "Position Y",
                    valueLabel = "${pttOffY.toInt()} dp",
                    value = pttOffY,
                    range = -120f..120f,
                    onChange = { pttOffY = it },
                    onCommit = { prefs.edit().putFloat(KEY_PTT_OFFSET_Y, pttOffY).apply() },
                )

                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        pttSize = PTT_DEFAULT_SIZE
                        pttWidth = PTT_DEFAULT_WIDTH_SCALE
                        pttRound = PTT_DEFAULT_CIRCULARITY
                        pttOffX = 0f
                        pttOffY = 0f
                        prefs.edit()
                            .putFloat(KEY_PTT_SIZE, pttSize)
                            .putFloat(KEY_PTT_WIDTH_SCALE, pttWidth)
                            .putFloat(KEY_PTT_CIRCULARITY, pttRound)
                            .putFloat(KEY_PTT_OFFSET_X, 0f)
                            .putFloat(KEY_PTT_OFFSET_Y, 0f)
                            .apply()
                    },
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextGray),
                    modifier = Modifier.fillMaxWidth().height(40.dp),
                ) {
                    Text("Reset to defaults", fontSize = 13.sp)
                }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Mic Settings — gain + squelch. Defaults to gain 1.0× and squelch
            // off so the user experience is unchanged unless they adjust.
            SettingsCard(title = "Microphone") {
                Text(
                    text = "Raise the gain if your voice isn't picked up; enable squelch if background noise gets transmitted.",
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(10.dp))

                // Gain slider
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Mic, contentDescription = null, tint = TextMuted, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Mic Gain", fontSize = 14.sp, color = TextGray, fontWeight = FontWeight.Medium)
                        Text(
                            String.format("%.2fx (%+.1f dB)", micGain, 20.0 * kotlin.math.log10(micGain.toDouble())),
                            fontSize = 11.sp,
                            color = TextMuted
                        )
                    }
                }
                Slider(
                    value = micGain,
                    onValueChange = { micGain = it },
                    onValueChangeFinished = {
                        prefs.edit().putFloat(KEY_MIC_GAIN, micGain).apply()
                        SassyTalkNative.setMicGain(micGain)
                    },
                    valueRange = 0.25f..4.0f,
                    steps = 14, // 0.25, 0.5, 0.75, ..., 4.0
                    colors = SliderDefaults.colors(
                        thumbColor = Teal,
                        activeTrackColor = Teal,
                        inactiveTrackColor = SurfaceBg
                    )
                )
                TextButton(
                    onClick = {
                        micGain = DEFAULT_MIC_GAIN
                        prefs.edit().putFloat(KEY_MIC_GAIN, micGain).apply()
                        SassyTalkNative.setMicGain(micGain)
                    }
                ) {
                    Text("Reset to 1.0×", fontSize = 11.sp, color = Cyan)
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Squelch toggle + threshold slider
                SettingsToggle(
                    icon = Icons.Default.GraphicEq,
                    title = "Noise Squelch",
                    description = "Drop quiet frames below the threshold to avoid transmitting background noise.",
                    checked = squelchOn,
                    onCheckedChange = { enabled ->
                        val newDbfs = if (enabled) -40 else 0
                        squelchDbfs = newDbfs
                        prefs.edit().putInt(KEY_SQUELCH_DBFS, newDbfs).apply()
                        SassyTalkNative.setSquelchDbfs(newDbfs)
                    }
                )
                if (squelchOn) {
                    Text(
                        text = "Threshold: $squelchDbfs dBFS",
                        fontSize = 11.sp,
                        color = TextMuted,
                        modifier = Modifier.padding(start = 30.dp)
                    )
                    Slider(
                        value = squelchDbfs.toFloat(),
                        onValueChange = { squelchDbfs = it.toInt() },
                        onValueChangeFinished = {
                            prefs.edit().putInt(KEY_SQUELCH_DBFS, squelchDbfs).apply()
                            SassyTalkNative.setSquelchDbfs(squelchDbfs)
                        },
                        valueRange = -60f..-10f,
                        steps = 9, // -60, -55, ..., -10
                        colors = SliderDefaults.colors(
                            thumbColor = Teal,
                            activeTrackColor = Teal,
                            inactiveTrackColor = SurfaceBg
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // v2.7.5: Playback — RX-side controls (incoming audio).
            // Three knobs that together address "audio is choppy and quiet":
            //   1. Volume — pre-AudioTrack gain multiplier (independent of
            //      system media volume); fixes "quiet".
            //   2. Speakerphone — loudspeaker vs earpiece routing; fixes
            //      "I can only hear it pressed to my ear".
            //   3. Buffer — Live-mode jitter pre-buffer size preset; trades
            //      latency for smoothness; fixes "choppy".
            SettingsCard(title = "Playback") {
                Text(
                    text = "Tune the incoming audio: boost quiet peers, pick the speaker, and absorb cellular jitter at the cost of a small delay.",
                    fontSize = 11.sp,
                    color = TextMuted,
                )
                Spacer(modifier = Modifier.height(10.dp))

                // RX Volume / gain slider
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.VolumeUp, contentDescription = null, tint = TextMuted, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("RX Volume", fontSize = 14.sp, color = TextGray, fontWeight = FontWeight.Medium)
                        Text(
                            String.format("%.2fx (%+.1f dB)", rxGain, 20.0 * kotlin.math.log10(rxGain.toDouble())),
                            fontSize = 11.sp,
                            color = TextMuted,
                        )
                    }
                }
                Slider(
                    value = rxGain,
                    onValueChange = { rxGain = it },
                    onValueChangeFinished = {
                        prefs.edit().putFloat(KEY_RX_GAIN, rxGain).apply()
                        SassyTalkNative.setRxGain(rxGain)
                    },
                    valueRange = 0.25f..4.0f,
                    steps = 14,  // 0.25, 0.5, …, 4.0
                    colors = SliderDefaults.colors(
                        thumbColor = Teal,
                        activeTrackColor = Teal,
                        inactiveTrackColor = SurfaceBg,
                    ),
                )
                TextButton(
                    onClick = {
                        rxGain = DEFAULT_RX_GAIN
                        prefs.edit().putFloat(KEY_RX_GAIN, rxGain).apply()
                        SassyTalkNative.setRxGain(rxGain)
                    }
                ) {
                    Text("Reset to 1.0×", fontSize = 11.sp, color = Cyan)
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Speakerphone vs earpiece
                SettingsToggle(
                    icon = if (speakerphoneOn) Icons.Default.VolumeUp else Icons.Default.PhoneInTalk,
                    title = if (speakerphoneOn) "Loud Speaker" else "Earpiece",
                    description = if (speakerphoneOn) {
                        "Route received voice through the main speaker (walkie-talkie default)."
                    } else {
                        "Route received voice through the earpiece (private listening — phone-call style)."
                    },
                    checked = speakerphoneOn,
                    onCheckedChange = { on ->
                        speakerphoneOn = on
                        prefs.edit().putBoolean(KEY_SPEAKERPHONE, on).apply()
                        SassyTalkNative.setSpeakerphone(on)
                    },
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Jitter buffer preset
                Text("Buffer", fontSize = 14.sp, color = TextGray, fontWeight = FontWeight.Medium)
                Text(
                    "Larger buffer = smoother audio on jittery networks, but more delay between PTT-press and audio.",
                    fontSize = 11.sp,
                    color = TextMuted,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf(
                        Triple("Low-Latency", 3, "60 ms"),
                        Triple("Balanced",    5, "100 ms"),
                        Triple("Smooth",      8, "160 ms"),
                    ).forEach { (label, frames, latency) ->
                        val selected = jitterFrames == frames
                        FilterChip(
                            selected = selected,
                            onClick = {
                                jitterFrames = frames
                                prefs.edit().putInt(KEY_JITTER_PREBUFFER, frames).apply()
                                SassyTalkNative.setJitterPrebufferFrames(frames)
                            },
                            label = {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(label, fontSize = 11.sp)
                                    Text(latency, fontSize = 9.sp, color = TextMuted)
                                }
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Cyan.copy(alpha = 0.2f),
                                selectedLabelColor = Cyan,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Group Voice — opt-in client-side mixing for 2-6 simultaneous
            // speakers. With this off, overlapping speakers are serialized
            // (classic walkie-talkie). With it on, they're PCM-mixed in real
            // time so the channel sounds like a real group conversation.
            SettingsCard(title = "Group Voice") {
                Text(
                    text = "Mix up to 6 overlapping speakers in real time instead of queueing them. Useful for active group channels; classic walkie-talkie behavior otherwise. Above 6 talkers the channel auto-falls-back to queue.",
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsToggle(
                    icon = Icons.Default.Groups,
                    title = "Live Group Mix",
                    description = "PCM-mix overlapping audio (2-6 speakers) instead of serializing",
                    checked = mixModeEnabled,
                    onCheckedChange = { enabled ->
                        mixModeEnabled = enabled
                        prefs.edit().putBoolean(KEY_ENABLE_MIX_MODE, enabled).apply()
                        SassyTalkNative.setMixModeEnabled(enabled)
                    }
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // AI Noise Suppression — spectral-subtraction / Wiener denoise on
            // the mic TX path. Default off (zero cost). For trucks/wind/sites.
            SettingsCard(title = "AI Noise Suppression") {
                Text(
                    text = "On-device denoise of your microphone (wind, engine, HVAC, crowd) before it's transmitted. Runs entirely on the phone.",
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsToggle(
                    icon = Icons.Default.GraphicEq,
                    title = "Noise Suppression",
                    description = "Clean up background noise on your outgoing voice",
                    checked = noiseSuppression,
                    onCheckedChange = { enabled ->
                        noiseSuppression = enabled
                        prefs.edit().putBoolean(KEY_NOISE_SUPPRESSION, enabled).apply()
                        SassyTalkNative.setNoiseSuppressionEnabled(enabled)
                    }
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // On-device translation — ML Kit + offline SpeechRecognizer. Configures
            // the app-scoped LiveTranslationBridge; captions keep running on the
            // main radio screen after leaving Settings.
            TranslationPanel()

            Spacer(modifier = Modifier.height(12.dp))

            // Privacy — sealed sender (metadata resistance). Blinds the relay's
            // room/peer/device fields behind rotating, key-derived HKDF handles
            // so the relay can't correlate who talks to whom or track a peer
            // over time. Coordinated: every peer must enable it (shared key).
            SettingsCard(title = "Privacy") {
                Text(
                    text = "Recommended on Cloudflare Relay. Sealed Sender replaces stable room/device names with rotating, key-derived handles so the relay only sees opaque tokens. Everyone in the channel must use the same setting (shared session key); mismatched peers land in different rooms. Toggling briefly reconnects. Local WiFi/Bluetooth paths are unaffected.",
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsToggle(
                    icon = Icons.Default.Lock,
                    title = "Sealed Sender",
                    description = "Blind relay room/peer/device metadata (anonymize relay)",
                    checked = sealedSender,
                    onCheckedChange = { enabled ->
                        sealedSender = enabled
                        prefs.edit().putBoolean(KEY_SEALED_SENDER, enabled).apply()
                        SassyTalkNative.setSealedSenderEnabled(enabled)
                        // Reconnect so the relay WS picks up the new (blinded or
                        // plaintext) room URL immediately.
                        onTransportPrefsChanged()
                    }
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Network — manual transport overrides. Defaults to both on
            // (current auto behavior). Turning Relay off keeps you LAN-only
            // for same-WiFi peers; turning WiFi off forces relay-only.
            SettingsCard(title = "Network") {
                Text(
                    text = "Relay-first: Cloudflare Relay is the common path so everyone can hear each other, even if some peers are on WiFi or Bluetooth. WiFi multicast runs alongside relay for nearby devices. Bluetooth is last-resort when there's no internet. The app stays on relay through brief drops instead of hopping between methods. Turning Relay off keeps audio LAN-local.",
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsToggle(
                    icon = Icons.Default.Wifi,
                    title = "WiFi Multicast",
                    description = "Local peers on the same WiFi network",
                    checked = wifiEnabled,
                    onCheckedChange = { enabled ->
                        wifiEnabled = enabled
                        prefs.edit().putBoolean(KEY_ENABLE_WIFI, enabled).apply()
                        onTransportPrefsChanged()
                    }
                )
                SettingsToggle(
                    icon = Icons.Default.Cloud,
                    title = "Cloudflare Relay",
                    description = "Long-distance backup for remote peers (not preferred when WiFi/BT works)",
                    checked = relayEnabled,
                    onCheckedChange = { enabled ->
                        relayEnabled = enabled
                        prefs.edit().putBoolean(KEY_ENABLE_RELAY, enabled).apply()
                        onTransportPrefsChanged()
                    }
                )
                if (!wifiEnabled && !relayEnabled) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Both disabled — audio only flows if Bluetooth peers are nearby and advertising. Bluetooth is independent of these toggles and runs in the background whenever the adapter is on.",
                        fontSize = 11.sp,
                        color = androidx.compose.ui.graphics.Color(0xFFFF9800)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Diagnostics — live overlay + one-shot dump for support threads.
            SettingsCard(title = "Diagnostics") {
                Text(
                    text = "Use the live panel while testing audio on the main radio screen. " +
                        "Tap the panel header to expand. Copy the full dump to paste into support.",
                    fontSize = 11.sp,
                    color = TextMuted,
                )
                Spacer(modifier = Modifier.height(8.dp))
                var testing by remember { mutableStateOf(false) }
                var testResult by remember { mutableStateOf<String?>(null) }
                Button(
                    onClick = {
                        testing = true
                        testResult = null
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { probeRelay() }
                            testResult = r
                            testing = false
                        }
                    },
                    enabled = !testing,
                    colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = DarkBg),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.NetworkPing, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (testing) "Testing…" else "Test Relay", fontSize = 14.sp)
                }
                if (testResult != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = testResult!!,
                        fontSize = 11.sp,
                        color = if (testResult!!.startsWith("OK")) Color(0xFF4CD964) else Color(0xFFFF6B6B),
                    )
                }

                // v2.7.2: "Show diagnostic info" — one-screen dump of every
                // useful debug field, with a copy-all action. The thing you
                // paste into a support thread when something's broken.
                Spacer(modifier = Modifier.height(12.dp))
                var showDiag by remember { mutableStateOf(false) }
                OutlinedButton(
                    onClick = { showDiag = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) {
                    Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Show Diagnostic Info", fontSize = 14.sp)
                }
                if (showDiag) {
                    DiagnosticInfoDialog(
                        walkieService = walkieService,
                        onDismiss = { showDiag = false },
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                val overlayOn by com.sassyconsulting.sassytalkie.debug.DiagnosticsPrefs
                    .overlayEnabled.collectAsState()
                SettingsToggle(
                    icon = Icons.Default.Visibility,
                    title = "Show diagnostics panel",
                    description = "Live HUD on the radio screen: transport, relay room, queues, peers",
                    checked = overlayOn,
                    onCheckedChange = {
                        com.sassyconsulting.sassytalkie.debug.DiagnosticsPrefs.setOverlayEnabled(it)
                    }
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            SettingsCard(title = "Background wake (OEM)") {
                Text(
                    text = com.sassyconsulting.sassytalkie.OemBatteryGuidance.summary() +
                        " Open battery / autostart settings if radio wake from a killed app is delayed.",
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(
                                com.sassyconsulting.sassytalkie.OemBatteryGuidance.primarySettingsIntent(context)
                            )
                        } catch (_: Throwable) {
                            context.startActivity(
                                com.sassyconsulting.sassytalkie.OemBatteryGuidance.appDetailsIntent(context)
                            )
                        }
                    },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) {
                    Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Open battery / autostart settings", fontSize = 14.sp)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            SettingsCard(title = "Technical audit") {
                Text(
                    text = com.sassyconsulting.sassytalkie.FipsProvider.ABOUT_STATUS + "\n" +
                        com.sassyconsulting.sassytalkie.FipsProvider.ABOUT_DETAIL,
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = com.sassyconsulting.sassytalkie.EmergencyAuditStore.DISCLAIMER,
                    fontSize = 11.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val json = walkieService?.auditStore()?.exportJson() ?: return@OutlinedButton
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_TEXT, json)
                            putExtra(
                                Intent.EXTRA_SUBJECT,
                                "SassyTalkie technical audit export — not a legal chain of custody",
                            )
                        }
                        context.startActivity(Intent.createChooser(send, "Export technical audit"))
                    },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    enabled = walkieService != null,
                ) {
                    Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Export technical audit", fontSize = 14.sp)
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { walkieService?.wipeSession("settings") },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    enabled = walkieService != null,
                ) {
                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Clear session keys", fontSize = 14.sp)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            SettingsCard(title = "About") {
                TextButton(
                    onClick = onShowAbout,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Text(
                        "SassyTalk ${com.sassyconsulting.sassytalkie.BuildConfig.VERSION_NAME} " +
                            "(${com.sassyconsulting.sassytalkie.BuildConfig.VERSION_CODE})",
                        color = Ui.Text, fontSize = 15.sp, modifier = Modifier.weight(1f),
                    )
                    Text("Details \u203a", color = Ui.TextDim, fontSize = 13.sp)
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

/**
 * v2.7.2 diagnostic-info sheet. Aggregates everything a troubleshooter would
 * need into one scrollable + copyable text block:
 *   - app build (version + versionCode + commit-ish)
 *   - device / OS (Build.MODEL, Build.MANUFACTURER, SDK)
 *   - native init status
 *   - session status (channels, active cohorts) from `getSessionStatus`
 *   - cache status from `getCacheStatus`
 *   - current network transport (ConnectivityManager snapshot)
 *     SettingsScreen doesn't bind to WalkieService directly; we read what
 *     ConnectivityManager reports right now instead, which is the same value
 *     the badge shows).
 *   - relay probe result (one-shot)
 *
 * NOT included by design: any session keys, encrypted blobs, or peer-identifying
 * tokens. Relay room and session ids are cut to their first 8 characters
 * (the full id is the relay join capability). The dump is safe to paste into
 * a support thread.
 */
@Composable
private fun DiagnosticInfoDialog(
    walkieService: com.sassyconsulting.sassytalkie.WalkieService?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dump by remember { mutableStateOf("Collecting…") }

    LaunchedEffect(Unit) {
        dump = withContext(Dispatchers.IO) {
            com.sassyconsulting.sassytalkie.debug.DiagnosticsCollector
                .buildTextDump(context, walkieService) + "\n--- Relay probe ---\n" + probeRelay()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("SassyTalkie diag", dump))
                    scope.launch { onDismiss() }
                }
            ) { Text("Copy") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
        title = { Text("Diagnostic Info") },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = dump,
                    fontSize = 11.sp,
                    color = TextGray,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                )
            }
        }
    )
}

/**
 * Probe the Cloudflare relay's /auth endpoint with a throwaway room ID.
 * ID and report HTTP status + round-trip ms. Blocking — caller must run on
 * Dispatchers.IO. Returns a single-line summary suitable for inline display.
 *
 * Uses /auth (not /health) because /auth requires AUTH_SECRET to be configured
 * on the server — a 200 or 500 here proves DNS + TLS + worker routing all
 * resolved; only a network error would prevent any response at all.
 */
private suspend fun probeRelay(): String {
    val start = System.currentTimeMillis()
    return try {
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val req = okhttp3.Request.Builder()
            .url("https://relay.sassyconsultingllc.com/auth?room=test-probe-0001")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val ms = System.currentTimeMillis() - start
            val tag = if (resp.code in 200..299 || resp.code == 500) "OK" else "WARN"
            "$tag · HTTP ${resp.code} · ${ms} ms"
        }
    } catch (t: Throwable) {
        val ms = System.currentTimeMillis() - start
        "FAIL · ${t.javaClass.simpleName}: ${t.message ?: "unknown"} · ${ms} ms"
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    SectionLabel(title)
    UiCard {
        Column(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
private fun SettingsToggle(
    icon: ImageVector,
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = TextMuted,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontSize = 14.sp, color = TextGray, fontWeight = FontWeight.Medium)
            Text(text = description, fontSize = 11.sp, color = TextMuted)
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Teal,
                checkedTrackColor = Teal.copy(alpha = 0.3f),
                uncheckedThumbColor = TextMuted,
                uncheckedTrackColor = SurfaceBg
            )
        )
    }
}

/**
 * One labelled slider for the PTT geometry card.
 *
 * Commits on release rather than on every pixel of drag: each change writes to
 * SharedPreferences, and a drag emits hundreds of values.
 */
@Composable
private fun PttSlider(
    label: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
) {
    Column(modifier = Modifier.padding(bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 14.sp, color = TextGray, fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.weight(1f))
            Text(valueLabel, fontSize = 11.sp, color = TextMuted)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onCommit,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Teal,
                activeTrackColor = Teal,
                inactiveTrackColor = SurfaceBg,
            ),
        )
    }
}
