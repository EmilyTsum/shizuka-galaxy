// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The trial notification's buttons. Not exported: only our own PendingIntents reach it. */
class TrialActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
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
            runCatching { ProcessBuilder("su", "-c", "shizuka trial $op $feature").start().waitFor() }
            pending.finish()
        }.start()
    }
}
