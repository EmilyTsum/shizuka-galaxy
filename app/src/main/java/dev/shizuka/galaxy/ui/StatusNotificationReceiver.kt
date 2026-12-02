// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.shizuka.galaxy.R

/**
 * Silent ongoing status notification shown while audio is playing (when enabled
 * by the user): codec, encoder level, bitrate and RSSI. Updated once a second
 * by the root helper; tapping opens [MainActivity].
 */
class StatusNotificationReceiver : BroadcastReceiver() {
    companion object {
        private const val CHANNEL = "status"
        private const val NOTIFICATION_ID = 0x53485A01
        private const val PKG = "dev.shizuka.galaxy"
        const val ACTION_UPDATE = "$PKG.action.STATUS_UPDATE"
        const val ACTION_CLEAR = "$PKG.action.STATUS_CLEAR"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val nm = context.getSystemService(NotificationManager::class.java)
        when (intent.action) {
            ACTION_CLEAR -> nm.cancel(NOTIFICATION_ID)
            ACTION_UPDATE -> {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, context.getString(R.string.status_notify_channel), NotificationManager.IMPORTANCE_LOW).apply {
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                    },
                )
                nm.notify(NOTIFICATION_ID, build(context, intent))
            }
        }
    }

    private fun build(context: Context, intent: Intent): Notification {
        val deviceName = intent.getStringExtra("device_name")?.ifEmpty { null }
        val codecType = intent.getIntExtra("codec_type", -1)
        val spec1 = intent.getLongExtra("codec_specific1", 0L)
        val rateHz = intent.getIntExtra("sample_rate_hz", 0)
        val level = intent.getIntExtra("level", -1)
        val lossless = intent.getBooleanExtra("lossless", false)
        val locked = intent.getBooleanExtra("locked", false)
        val lockLevel = intent.getIntExtra("lock_level", 0)
        val bitrateKbps = intent.getLongExtra("bitrate_kbps", -1L)
        val rssiDbm = intent.getIntExtra("rssi_dbm", Int.MIN_VALUE)

        val codecName = when (codecType) {
            0 -> "SBC"; 1 -> "AAC"; 2 -> "aptX"; 3 -> "aptX HD"; 4 -> "LDAC"; 5 -> "LC3"; 6 -> "Opus"
            7 -> when (spec1) {
                4096L -> "aptX Adaptive HQ"
                8192L -> "aptX Adaptive LL"
                else -> "aptX Adaptive"
            }
            12 -> "aptX Lossless"; 13 -> "aptX LL"
            else -> context.getString(R.string.codec_unknown, codecType)
        }
        val khz = if (rateHz <= 0) "" else if (rateHz % 1000 == 0) " ${rateHz / 1000} kHz" else " %.1f kHz".format(rateHz / 1000.0)
        val levelText = when {
            level >= 0 && lossless -> context.getString(R.string.quality_level_lossless, level)
            level >= 0 && locked -> context.getString(R.string.quality_level_locked, level)
            level >= 0 -> context.getString(R.string.quality_level, level)
            locked && lockLevel > 0 -> context.getString(R.string.quality_level_locked, lockLevel)
            else -> null
        }
        val title = listOfNotNull("$codecName$khz", levelText).joinToString(" · ")
        val body = listOfNotNull(
            bitrateKbps.takeIf { it > 0 }?.let { context.getString(R.string.kbps, it) },
            rssiDbm.takeIf { it != Int.MIN_VALUE }?.let { context.getString(R.string.link_rssi, it) },
        ).joinToString(" · ").ifEmpty {
            if (codecType == 7 || codecType == 12) context.getString(R.string.quality_reading) else ""
        }

        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .apply { if (deviceName != null) setSubText(deviceName) }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open)
            .build()
    }
}
