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
            // An apply takes 20-30 s, past a receiver's time limit (it was an
            // ANR). Only start the request; the helper posts the result.
            runCatching { RootShell.start("apply") }
                .onFailure { TrialReceiver().showApplyResult(context, false, it.message ?: it.toString()) }
            return
        }
        val feature = intent.getStringExtra("feature")?.takeIf { TrialReceiver.FEATURE.matches(it) } ?: return
        val op = when (intent.action) {
            TrialReceiver.ACTION_CONFIRM -> "confirm"
            TrialReceiver.ACTION_ROLLBACK -> "rollback"
            else -> return
        }
        context.getSystemService(NotificationManager::class.java).cancel(feature.hashCode())
        // The helper answers with TRIAL_ENDED, which posts the result; waiting
        // here for the restart would run past the receiver's time limit.
        runCatching { RootShell.start("trial", op, feature) }
    }
}
