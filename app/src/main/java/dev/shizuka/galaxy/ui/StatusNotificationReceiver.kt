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
        @Volatile private var channelReady = false
    }

    override fun onReceive(context: Context, intent: Intent) {
        val nm = context.getSystemService(NotificationManager::class.java)
        when (intent.action) {
            ACTION_CLEAR -> nm.cancel(NOTIFICATION_ID)
            ACTION_UPDATE -> {
                if (!channelReady) {
                    if (nm.getNotificationChannel(CHANNEL) == null) {
                        nm.createNotificationChannel(
                            NotificationChannel(CHANNEL, context.getString(R.string.status_notify_channel), NotificationManager.IMPORTANCE_LOW).apply {
                                setShowBadge(false)
                                setSound(null, null)
                                enableVibration(false)
                            },
                        )
                    }
                    channelReady = true
                }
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
        val lostPerS = intent.getFloatExtra("lost_per_s", -1f)

        val codecName = CodecLabels.name(context, codecType, spec1)
        val khz = if (rateHz <= 0) "" else " ${CodecLabels.khz(rateHz)} kHz"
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
            lostPerS.takeIf { it >= 0.05f }?.let { context.getString(R.string.status_lost, it) },
        ).joinToString(" · ").ifEmpty {
            if (codecType == CodecLabels.APTX_ADAPTIVE || codecType == CodecLabels.APTX_LOSSLESS || codecType == CodecLabels.QLEA) {
                context.getString(R.string.quality_reading)
            } else {
                ""
            }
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
