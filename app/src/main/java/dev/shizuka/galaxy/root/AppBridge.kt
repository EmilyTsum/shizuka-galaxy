// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

/**
 * Tells the app about trials so it can show the confirm notification
 * (design #18). The app answers through the CLI (`shizuka trial confirm`).
 * Best effort: without the app the trial still rolls back on time.
 */
object AppBridge {
    private const val PACKAGE = "dev.shizuka.galaxy"
    private const val RECEIVER = "$PACKAGE/.ui.TrialReceiver"
    const val ACTION_STARTED = "$PACKAGE.action.TRIAL_STARTED"
    const val ACTION_ENDED = "$PACKAGE.action.TRIAL_ENDED"

    // FLAG_RECEIVER_FOREGROUND | FLAG_INCLUDE_STOPPED_PACKAGES
    private const val FLAGS = "0x10000020"

    fun trialStarted(feature: String, deadlineMs: Long) {
        Sys.run("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
        broadcast(ACTION_STARTED, "--es", "feature", feature, "--el", "deadline", deadlineMs.toString())
    }

    /** [outcome]: confirmed / rolled_back. */
    fun trialEnded(feature: String, outcome: String, note: String?) {
        broadcast(ACTION_ENDED, "--es", "feature", feature, "--es", "outcome", outcome, "--es", "note", note ?: "")
    }

    private fun broadcast(action: String, vararg extras: String) {
        Sys.run("am", "broadcast", "--user", "0", "-f", FLAGS, "-n", RECEIVER, "-a", action, *extras)
    }
}
