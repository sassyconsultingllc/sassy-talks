// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

/**
 * When to prompt for a battery-optimization exemption. Pure/JVM-testable.
 *
 * On aggressive OEMs a killed app is unreachable until opened (the FCM cold
 * path needs a notification tap by design), so walkie reachability is the
 * core-function justification for REQUEST_IGNORE_BATTERY_OPTIMIZATIONS.
 * Prompt at most rarely: a dismissal suppresses the banner for 30 days;
 * the Settings entry itself stays available manually at all times.
 */
object BatteryExemptionPolicy {
    const val REASK_AFTER_MS: Long = 30L * 24 * 60 * 60 * 1000

    fun shouldPrompt(
        isIgnoringBatteryOptimizations: Boolean,
        dismissedAtMs: Long,
        nowMs: Long,
    ): Boolean {
        if (isIgnoringBatteryOptimizations) return false
        if (dismissedAtMs <= 0L) return true
        return nowMs - dismissedAtMs >= REASK_AFTER_MS
    }
}
