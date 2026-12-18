// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.shizuka.galaxy.core.stringOrNull

/**
 * Updating the app cancels its PendingIntents, so the buttons of a trial or
 * apply notification posted before the update do nothing. Post the notifications
 * of trials still running and features waiting to be applied again, with fresh buttons.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        Thread({
            try {
                runCatching {
                    val features = RootShell.shizukaJson("status", timeoutSeconds = 6L)
                        .optJSONObject("helper_status")
                        ?.optJSONObject("features")
                        ?: return@runCatching
                    val receiver = TrialReceiver()
                    val pendingApply = mutableListOf<String>()
                    for (name in features.keys()) {
                        if (!TrialReceiver.FEATURE.matches(name)) continue
                        val f = features.optJSONObject(name) ?: continue
                        if (f.stringOrNull("phase") == "trial") {
                            val deadline = System.currentTimeMillis() + f.optLong("trial_remaining_s") * 1000
                            receiver.showStarted(context, name, deadline)
                        }
                        if (f.optBoolean("pending_apply")) {
                            pendingApply += name
                        }
                    }
                    if (pendingApply.isNotEmpty()) {
                        receiver.showApplyAvailable(context, pendingApply)
                    }
                }
            } finally {
                pending.finish()
            }
        }, "shizuka-pkg-replaced").apply {
            isDaemon = true
            start()
        }
    }
}
