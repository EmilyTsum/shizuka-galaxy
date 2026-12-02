// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.content.ComponentName
import android.content.Intent

/**
 * Tells the app about trials (design #18) and live playback status
 * notifications. Uses direct Binder broadcasts via IActivityManager so 1 Hz
 * status updates never fork `am` processes, with `am broadcast` fallback.
 */
object AppBridge {
    private const val PACKAGE = "dev.shizuka.galaxy"
    private const val TRIAL_RECEIVER = "$PACKAGE/.ui.TrialReceiver"
    private const val STATUS_RECEIVER_CLASS = "$PACKAGE.ui.StatusNotificationReceiver"
    const val ACTION_STARTED = "$PACKAGE.action.TRIAL_STARTED"
    const val ACTION_ENDED = "$PACKAGE.action.TRIAL_ENDED"
    const val ACTION_APPLY_AVAILABLE = "$PACKAGE.action.APPLY_AVAILABLE"
    const val ACTION_APPLY_CLEARED = "$PACKAGE.action.APPLY_CLEARED"
    const val ACTION_APPLY_RESULT = "$PACKAGE.action.APPLY_RESULT"
    const val ACTION_STATUS_UPDATE = "$PACKAGE.action.STATUS_UPDATE"
    const val ACTION_STATUS_CLEAR = "$PACKAGE.action.STATUS_CLEAR"

    // FLAG_RECEIVER_FOREGROUND | FLAG_INCLUDE_STOPPED_PACKAGES
    private const val FLAGS_INT = 0x10000020
    private const val FLAGS = "0x10000020"
    @Volatile private var notifPermissionGranted = false

    fun trialStarted(feature: String, deadlineMs: Long) {
        ensureNotificationPermission()
        broadcast(ACTION_STARTED, "--es", "feature", feature, "--el", "deadline", deadlineMs.toString())
    }

    /** [outcome]: confirmed / rolled_back. */
    fun trialEnded(feature: String, outcome: String, note: String?) {
        broadcast(ACTION_ENDED, "--es", "feature", feature, "--es", "outcome", outcome, "--es", "note", note ?: "")
    }

    /** Features that are on but not applied since the phone started ([features]: keys, comma-joined). */
    fun applyAvailable(features: List<String>) {
        ensureNotificationPermission()
        broadcast(ACTION_APPLY_AVAILABLE, "--es", "features", features.joinToString(","))
    }

    fun applyCleared() {
        broadcast(ACTION_APPLY_CLEARED)
    }

    /** How an apply request ended, for the notification (the app does not wait for it). */
    fun applyResult(ok: Boolean, message: String) {
        broadcast(ACTION_APPLY_RESULT, "--ez", "ok", ok.toString(), "--es", "message", message)
    }

    fun updateStatusNotification(
        deviceName: String?, codecType: Int, spec1: Long, rateHz: Int,
        level: Int?, lossless: Boolean, locked: Boolean, lockLevel: Int,
        bitrateKbps: Long?, rssiDbm: Int?, lostPerS: Double? = null,
    ) {
        ensureNotificationPermission()
        val intent = Intent(ACTION_STATUS_UPDATE)
            .setComponent(ComponentName(PACKAGE, STATUS_RECEIVER_CLASS))
            .addFlags(FLAGS_INT)
            .putExtra("device_name", deviceName ?: "")
            .putExtra("codec_type", codecType)
            .putExtra("codec_specific1", spec1)
            .putExtra("sample_rate_hz", rateHz)
            .putExtra("level", level ?: -1)
            .putExtra("lossless", lossless)
            .putExtra("locked", locked)
            .putExtra("lock_level", lockLevel)
            .putExtra("bitrate_kbps", bitrateKbps ?: -1L)
            .putExtra("rssi_dbm", rssiDbm ?: Int.MIN_VALUE)
            .putExtra("lost_per_s", lostPerS?.toFloat() ?: -1f)
        if (!sendBinderBroadcast(intent)) {
            Sys.run(
                "am", "broadcast", "--user", "0", "-f", FLAGS, "-n", "$PACKAGE/.ui.StatusNotificationReceiver",
                "-a", ACTION_STATUS_UPDATE,
                "--es", "device_name", deviceName ?: "",
                "--ei", "codec_type", codecType.toString(),
                "--el", "codec_specific1", spec1.toString(),
                "--ei", "sample_rate_hz", rateHz.toString(),
                "--ei", "level", (level ?: -1).toString(),
                "--ez", "lossless", lossless.toString(),
                "--ez", "locked", locked.toString(),
                "--ei", "lock_level", lockLevel.toString(),
                "--el", "bitrate_kbps", (bitrateKbps ?: -1L).toString(),
                "--ei", "rssi_dbm", (rssiDbm ?: Int.MIN_VALUE).toString(),
                "--ef", "lost_per_s", (lostPerS ?: -1.0).toString(),
            )
        }
    }

    fun clearStatusNotification() {
        val intent = Intent(ACTION_STATUS_CLEAR)
            .setComponent(ComponentName(PACKAGE, STATUS_RECEIVER_CLASS))
            .addFlags(FLAGS_INT)
        if (!sendBinderBroadcast(intent)) {
            Sys.run("am", "broadcast", "--user", "0", "-f", FLAGS, "-n", "$PACKAGE/.ui.StatusNotificationReceiver", "-a", ACTION_STATUS_CLEAR)
        }
    }

    private fun ensureNotificationPermission() {
        if (notifPermissionGranted) return
        if (runCatching { Sys.run("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS") }.isSuccess) {
            notifPermissionGranted = true
        }
    }

    private fun sendBinderBroadcast(intent: Intent): Boolean = runCatching {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null) ?: return false
        val method = am.javaClass.methods.firstOrNull { m ->
            m.name == "broadcastIntentWithFeature" && m.parameterTypes.any { it == Intent::class.java }
        } ?: return false
        val params = method.parameterTypes
        var intSeen = 0
        val args = Array<Any?>(params.size) { i ->
            when (params[i]) {
                Intent::class.java -> intent
                Int::class.javaPrimitiveType -> {
                    val v = when {
                        i == params.lastIndex -> 0 // userId = UserHandle.USER_SYSTEM
                        intSeen == 0 -> 0 // resultCode
                        else -> -1 // appOp = OP_NONE
                    }
                    intSeen++
                    v
                }
                Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }
        val rc = method.invoke(am, *args) as? Int ?: -1
        rc == 0
    }.getOrDefault(false)

    private fun broadcast(action: String, vararg extras: String) {
        Sys.run("am", "broadcast", "--user", "0", "-f", FLAGS, "-n", TRIAL_RECEIVER, "-a", action, *extras)
    }
}
