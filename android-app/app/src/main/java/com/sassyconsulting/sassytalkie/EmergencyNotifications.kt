// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build

/**
 * The one alarm-class channel for teammates' SOS / man-down, shared by the
 * radio service (live beacons) and the FCM handler (cold wake of a sleeping
 * phone). Creating a channel that already exists is a no-op, so both callers
 * can ensure it.
 */
object EmergencyNotifications {
    const val CHANNEL_ID = "sassytalkie_emergency"
    const val TAG = "peer_emergency"
    /** Notification id for the content-free "emergency on your channel" wake. */
    const val WAKE_ID = 4242

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Emergencies from your team",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "SOS and man-down alerts from people on your channel"
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            setBypassDnd(true)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }
}
