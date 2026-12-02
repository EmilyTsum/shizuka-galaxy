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
 * Trial notification (design #18). The helper broadcasts TRIAL_STARTED /
 * TRIAL_ENDED here (exported, but only to senders holding DUMP: root and
 * shell). The buttons go to [TrialActionReceiver], which is not exported, and
 * answer through the CLI as root. If nobody answers, the helper rolls back
 * on its own.
 */
class TrialReceiver : BroadcastReceiver() {
    companion object {
        private const val CHANNEL = "trial"
        private const val PKG = "dev.shizuka.galaxy"
        const val ACTION_STARTED = "$PKG.action.TRIAL_STARTED"
        const val ACTION_ENDED = "$PKG.action.TRIAL_ENDED"
        const val ACTION_CONFIRM = "$PKG.action.TRIAL_CONFIRM"
        const val ACTION_ROLLBACK = "$PKG.action.TRIAL_ROLLBACK"
        val FEATURE = Regex("[a-z_]{1,32}")
    }

    override fun onReceive(context: Context, intent: Intent) {
        val feature = intent.getStringExtra("feature")?.takeIf { FEATURE.matches(it) } ?: return
        when (intent.action) {
            ACTION_STARTED -> showStarted(context, feature, intent.getLongExtra("deadline", 0))
            ACTION_ENDED -> {
                val confirmed = intent.getStringExtra("outcome") == "confirmed"
                manager(context).notify(feature.hashCode(), ended(context, feature, confirmed, intent.getStringExtra("note")))
            }
        }
    }

    private fun manager(context: Context): NotificationManager {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.trial_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        return nm
    }

    fun showStarted(context: Context, feature: String, deadline: Long) {
        manager(context).notify(feature.hashCode(), started(context, feature, deadline))
    }

    private fun label(context: Context, feature: String) = when (feature) {
        "quality_lock" -> context.getString(R.string.feature_quality_lock)
        "aptx" -> context.getString(R.string.feature_aptx)
        "qhs" -> context.getString(R.string.feature_qhs)
        else -> feature
    }

    private fun action(context: Context, action: String, feature: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, feature.hashCode() * 4 + code,
            Intent(context, TrialActionReceiver::class.java).setAction(action).putExtra("feature", feature),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun started(context: Context, feature: String, deadline: Long): Notification {
        val b = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.trial_title, label(context, feature)))
            .setContentText(context.getString(R.string.trial_text))
            .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.trial_text)))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.trial_confirm),
                action(context, ACTION_CONFIRM, feature, 1)).build())
            .addAction(Notification.Action.Builder(null, context.getString(R.string.trial_rollback),
                action(context, ACTION_ROLLBACK, feature, 2)).build())
        if (deadline > System.currentTimeMillis()) {
            b.setWhen(deadline).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
                .setTimeoutAfter(deadline - System.currentTimeMillis() + 10_000)
        }
        return b.build()
    }

    private fun ended(context: Context, feature: String, confirmed: Boolean, note: String?): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(
                if (confirmed) R.string.trial_confirmed else R.string.trial_rolled_back, label(context, feature)))
            .apply { if (!confirmed && !note.isNullOrEmpty()) setContentText(note) }
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            .build()
}
