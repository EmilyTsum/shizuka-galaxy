// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Updating the app cancels its PendingIntents, so the buttons of a trial
 * notification posted before the update do nothing. Post the notifications
 * of trials still running again, with fresh buttons.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        Thread {
            runCatching {
                val features = RootShell.shizukaJson("status").optJSONObject("helper_status")?.optJSONObject("features")
                    ?: return@runCatching
                for (name in features.keys()) {
                    val f = features.getJSONObject(name)
                    if (f.optString("phase") != "trial" || !TrialReceiver.FEATURE.matches(name)) continue
                    val deadline = System.currentTimeMillis() + f.optLong("trial_remaining_s") * 1000
                    TrialReceiver().showStarted(context, name, deadline)
                }
            }
            pending.finish()
        }.start()
    }
}
