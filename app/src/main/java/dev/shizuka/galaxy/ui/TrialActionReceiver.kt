// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The trial and apply notifications' buttons. Not exported: only our own PendingIntents reach it. */
class TrialActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == TrialReceiver.ACTION_APPLY) {
            TrialReceiver().showApplying(context)
            val pending = goAsync()
            Thread {
                val answer = runCatching { RootShell.shizukaJson("apply") }
                val ok = answer.getOrNull()?.optBoolean("ok") == true
                val message = answer.fold({ it.optString("message") }, { it.message ?: it.toString() })
                runCatching { TrialReceiver().showApplyResult(context, ok, message) }
                pending.finish()
            }.start()
            return
        }
        val feature = intent.getStringExtra("feature")?.takeIf { TrialReceiver.FEATURE.matches(it) } ?: return
        val op = when (intent.action) {
            TrialReceiver.ACTION_CONFIRM -> "confirm"
            TrialReceiver.ACTION_ROLLBACK -> "rollback"
            else -> return
        }
        context.getSystemService(NotificationManager::class.java).cancel(feature.hashCode())
        val pending = goAsync()
        Thread {
            // The helper answers with TRIAL_ENDED, which posts the result.
            runCatching { RootShell.start("trial", op, feature).waitFor() }
            pending.finish()
        }.start()
    }
}
