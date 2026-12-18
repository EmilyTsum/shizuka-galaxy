// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** The trial and apply notifications' buttons. Not exported: only our own PendingIntents reach it. */
class TrialActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.action == TrialReceiver.ACTION_APPLY) {
            TrialReceiver().showApplying(app)
            // An apply takes 20-30 s, past a receiver's time limit (it was an ANR).
            // Keep the receiver alive briefly via goAsync() so `su` can launch and send
            // the request before Android reclaims the process; the helper posts the result.
            runBounded(
                goAsync(),
                onStartFailure = { TrialReceiver().showApplyResult(app, false, it.message ?: it.toString()) },
                "apply",
            )
            return
        }
        val feature = intent.getStringExtra("feature")?.takeIf { TrialReceiver.FEATURE.matches(it) } ?: return
        val op = when (intent.action) {
            TrialReceiver.ACTION_CONFIRM -> "confirm"
            TrialReceiver.ACTION_ROLLBACK -> "rollback"
            else -> return
        }
        app.getSystemService(NotificationManager::class.java).cancel(feature.hashCode())
        // The helper answers with TRIAL_ENDED, which posts the result; wait briefly
        // so `su` starts cleanly without risking the 10 s broadcast timeout.
        runBounded(
            goAsync(),
            onStartFailure = { TrialReceiver().showTrialError(app, feature, it.message ?: it.toString()) },
            "trial", op, feature,
        )
    }

    private fun runBounded(pending: PendingResult, onStartFailure: ((Throwable) -> Unit)?, vararg args: String) {
        Thread({
            try {
                val proc = try {
                    RootShell.start(*args)
                } catch (t: Throwable) {
                    onStartFailure?.invoke(t)
                    return@Thread
                }
                runCatching { proc.outputStream.close() }
                drainAsync(proc.inputStream, "trial-action-out")
                drainAsync(proc.errorStream, "trial-action-err")
                runCatching { proc.waitFor(WAIT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pending.finish()
            }
        }, "trial-action").apply {
            isDaemon = true
            start()
        }
    }

    private fun drainAsync(stream: InputStream, name: String) {
        Thread({
            runCatching {
                stream.use { s ->
                    val buf = ByteArray(4096)
                    while (s.read(buf) != -1) Unit
                }
            }
        }, name).apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        private const val WAIT_SECONDS = 3L
    }
}
