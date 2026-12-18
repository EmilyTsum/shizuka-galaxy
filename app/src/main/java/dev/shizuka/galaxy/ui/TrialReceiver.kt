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
 * Trial notification (design #18) and the "apply" notification after a
 * boot. The helper broadcasts TRIAL_STARTED / TRIAL_ENDED / APPLY_AVAILABLE /
 * APPLY_CLEARED here (exported, but only to senders holding DUMP: root and
 * shell). The buttons go to [TrialActionReceiver], which is not exported, and
 * answer through the CLI as root. If nobody answers a trial, the helper rolls
 * back on its own; features waiting to be applied just keep waiting.
 */
class TrialReceiver : BroadcastReceiver() {
    companion object {
        private const val CHANNEL = "trial"
        private const val PKG = "dev.shizuka.galaxy"
        const val ACTION_STARTED = "$PKG.action.TRIAL_STARTED"
        const val ACTION_ENDED = "$PKG.action.TRIAL_ENDED"
        const val ACTION_CONFIRM = "$PKG.action.TRIAL_CONFIRM"
        const val ACTION_ROLLBACK = "$PKG.action.TRIAL_ROLLBACK"
        const val ACTION_APPLY_AVAILABLE = "$PKG.action.APPLY_AVAILABLE"
        const val ACTION_APPLY_CLEARED = "$PKG.action.APPLY_CLEARED"
        const val ACTION_APPLY = "$PKG.action.APPLY"
        const val ACTION_APPLY_RESULT = "$PKG.action.APPLY_RESULT"
        const val APPLY_ID = 0x5a17
        val FEATURE = Regex("[a-z_]{1,32}")
        private val FEATURES = Regex("[a-z_]{1,32}(,[a-z_]{1,32}){0,15}")
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_APPLY_AVAILABLE -> {
                val features = intent.getStringExtra("features")?.takeIf { FEATURES.matches(it) } ?: return
                manager(context).notify(APPLY_ID, applyAvailable(context, features.split(',')))
                return
            }
            ACTION_APPLY_CLEARED -> { manager(context).cancel(APPLY_ID); return }
            ACTION_APPLY_RESULT -> {
                showApplyResult(context, intent.getBooleanExtra("ok", false), intent.getStringExtra("message").orEmpty())
                return
            }
        }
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

    fun showApplyAvailable(context: Context, features: List<String>) {
        if (features.isEmpty()) return
        manager(context).notify(APPLY_ID, applyAvailable(context, features))
    }

    private fun label(context: Context, feature: String) = FeatureLabels.title(context, feature)

    private fun applyAvailable(context: Context, features: List<String>): Notification {
        val text = context.getString(R.string.apply_text, features.joinToString(" / ") { label(context, it) })
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.apply_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(PendingIntent.getActivity(context, APPLY_ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(Notification.Action.Builder(null, context.getString(R.string.apply_button),
                PendingIntent.getBroadcast(context, APPLY_ID,
                    Intent(context, TrialActionReceiver::class.java).setAction(ACTION_APPLY),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .build()
    }

    fun showApplying(context: Context) {
        manager(context).notify(APPLY_ID, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.apply_working))
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setTimeoutAfter(180_000) // the helper's result replaces it
            .build())
    }

    /**
     * The outcome of an apply (sent by the helper), under its own id:
     * the helper's "nothing left to apply" message cancels the apply one.
     */
    fun showApplyResult(context: Context, ok: Boolean, message: String) {
        manager(context).cancel(APPLY_ID)
        manager(context).notify(APPLY_ID + 1, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (ok) R.string.apply_done else R.string.apply_failed))
            .apply { if (!ok) FeatureLabels.humanize(context, message).let { setContentText(it).setStyle(Notification.BigTextStyle().bigText(it)) } }
            .setAutoCancel(true)
            .setTimeoutAfter(if (ok) 15_000 else 120_000)
            .build())
    }

    fun showTrialError(context: Context, feature: String, message: String) {
        val text = context.getString(R.string.request_failed, FeatureLabels.humanize(context, message))
        manager(context).notify(feature.hashCode(), Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.trial_title, label(context, feature)))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            .build())
    }

    private fun action(context: Context, action: String, feature: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, feature.hashCode() * 4 + code,
            Intent(context, TrialActionReceiver::class.java).setAction(action).putExtra("feature", feature),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun started(context: Context, feature: String, deadline: Long): Notification {
        val open = PendingIntent.getActivity(
            context, feature.hashCode() * 4,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.trial_title, label(context, feature)))
            .setContentText(context.getString(R.string.trial_text))
            .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.trial_text)))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open)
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
            .apply {
                if (!confirmed && !note.isNullOrEmpty()) {
                    val text = FeatureLabels.humanize(context, note)
                    setContentText(text)
                    setStyle(Notification.BigTextStyle().bigText(text))
                }
            }
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            .build()
}
