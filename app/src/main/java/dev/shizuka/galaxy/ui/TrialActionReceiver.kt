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
                onFailure = { TrialReceiver().showApplyResult(app, false, it.message ?: it.toString()) },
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
            onFailure = { TrialReceiver().showTrialError(app, feature, it.message ?: it.toString()) },
            "trial", op, feature,
        )
    }

    private fun runBounded(pending: PendingResult, onFailure: ((Throwable) -> Unit)?, vararg args: String) {
        Thread({
            try {
                val proc = try {
                    RootShell.start(*args)
                } catch (t: Throwable) {
                    onFailure?.invoke(t)
                    return@Thread
                }
                runCatching { proc.outputStream.close() }
                val outBuf = StringBuilder()
                val errBuf = StringBuilder()
                val tOut = drainAsync(proc.inputStream, "trial-action-out", outBuf)
                val tErr = drainAsync(proc.errorStream, "trial-action-err", errBuf)
                val exited = runCatching { proc.waitFor(WAIT_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false)
                if (exited) {
                    runCatching { tOut.join(300) }
                    runCatching { tErr.join(300) }
                    val rc = runCatching { proc.exitValue() }.getOrDefault(0)
                    if (rc != 0) {
                        val detail = errBuf.toString().trim().ifEmpty { outBuf.toString().trim() }
                            .ifEmpty { "shizuka exited $rc" }
                        onFailure?.invoke(java.io.IOException(detail))
                    }
                }
            } finally {
                pending.finish()
            }
        }, "trial-action").apply {
            isDaemon = true
            start()
        }
    }

    private fun drainAsync(stream: InputStream, name: String, sink: StringBuilder): Thread =
        Thread({
            runCatching {
                stream.use { s ->
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = s.read(buf)
                        if (n == -1) break
                        if (sink.length < 4096) {
                            sink.append(String(buf, 0, n, Charsets.UTF_8))
                        }
                    }
                }
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    companion object {
        private const val WAIT_SECONDS = 7L
    }
}
