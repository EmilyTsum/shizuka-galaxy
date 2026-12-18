// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.content.ComponentName
import android.content.Intent
import android.os.RemoteException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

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
    @Volatile private var cachedAm: Any? = null
    @Volatile private var cachedBroadcastMethod: Method? = null
    private val binderLock = Any()

    private fun log(msg: String) = println("${System.currentTimeMillis()} appbridge: $msg")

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

    /** Shows or updates the playback notification with [status]. Returns whether delivery succeeded. */
    fun updateStatusNotification(status: PlaybackStatus): Boolean {
        ensureNotificationPermission()
        return sendToStatusReceiver(ACTION_STATUS_UPDATE, status.extras())
    }

    fun clearStatusNotification(): Boolean = sendToStatusReceiver(ACTION_STATUS_CLEAR, emptyList())

    /** A direct Binder broadcast to StatusNotificationReceiver, or `am broadcast` if that fails. */
    private fun sendToStatusReceiver(action: String, extras: List<Pair<String, Any>>): Boolean {
        val intent = Intent(action).setComponent(ComponentName(PACKAGE, STATUS_RECEIVER_CLASS)).addFlags(FLAGS_INT)
        val amArgs = mutableListOf<String>()
        for ((k, v) in extras) {
            val flag = when (v) {
                is String -> { intent.putExtra(k, v); "--es" }
                is Int -> { intent.putExtra(k, v); "--ei" }
                is Long -> { intent.putExtra(k, v); "--el" }
                is Boolean -> { intent.putExtra(k, v); "--ez" }
                is Float -> { intent.putExtra(k, v); "--ef" }
                else -> throw IllegalArgumentException("extra $k: ${v::class.java}")
            }
            amArgs += listOf(flag, k, v.toString())
        }
        if (sendBinderBroadcast(intent)) return true
        val out = runCatching {
            Sys.run("am", "broadcast", "--user", "0", "-f", FLAGS, "-n", "$PACKAGE/.ui.StatusNotificationReceiver", "-a", action, *amArgs.toTypedArray())
        }.onFailure {
            log("am broadcast $action failed: ${it.message}")
        }.getOrNull() ?: return false
        if (out.code != 0) {
            log("am broadcast $action exited ${out.code}: ${out.text}")
            return false
        }
        return true
    }

    private fun ensureNotificationPermission() {
        if (notifPermissionGranted) return
        // Sys.run reports failure in its exit code (e.g. the app is not installed
        // yet), so check it: otherwise a failed grant is never tried again.
        if (runCatching { Sys.run("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS").code == 0 }.getOrDefault(false)) {
            notifPermissionGranted = true
        }
    }

    private fun resolveActivityManager(): Pair<Any, Method>? = synchronized(binderLock) {
        val am = cachedAm
        val method = cachedBroadcastMethod
        if (am != null && method != null) return am to method
        val resolvedAm = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null) ?: return null
        val resolvedMethod = resolvedAm.javaClass.methods.firstOrNull { m ->
            m.name == "broadcastIntentWithFeature" && m.parameterTypes.any { it == Intent::class.java }
        } ?: return null
        cachedAm = resolvedAm
        cachedBroadcastMethod = resolvedMethod
        resolvedAm to resolvedMethod
    }

    private fun invalidateActivityManager() = synchronized(binderLock) {
        cachedAm = null
        cachedBroadcastMethod = null
    }

    private fun sendBinderBroadcast(intent: Intent): Boolean = try {
        val (am, method) = resolveActivityManager() ?: return false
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
        if (rc != 0) {
            log("binder broadcast ${intent.action} returned $rc")
            false
        } else {
            true
        }
    } catch (t: Throwable) {
        val cause = if (t is InvocationTargetException) t.cause ?: t else t
        if (cause is RemoteException) invalidateActivityManager()
        log("binder broadcast ${intent.action} failed: ${cause.javaClass.simpleName}: ${cause.message}")
        false
    }

    private fun broadcast(action: String, vararg extras: String) {
        Sys.run("am", "broadcast", "--user", "0", "-f", FLAGS, "-n", TRIAL_RECEIVER, "-a", action, *extras)
    }
}

/**
 * What the playback notification shows (see StatusNotificationReceiver). A
 * value equal to the last one sent needs no update.
 */
data class PlaybackStatus(
    val deviceName: String?,
    val codecType: Int,
    val spec1: Long,
    val rateHz: Int,
    val level: Int?,
    val lossless: Boolean,
    val locked: Boolean,
    val lockLevel: Int,
    val bitrateKbps: Long?,
    val rssiDbm: Int?,
    val lostPerS: Double? = null,
) {
    /** The receiver's extras; a missing value is its sentinel (-1, Int.MIN_VALUE). */
    fun extras(): List<Pair<String, Any>> = listOf(
        "device_name" to (deviceName ?: ""),
        "codec_type" to codecType,
        "codec_specific1" to spec1,
        "sample_rate_hz" to rateHz,
        "level" to (level ?: -1),
        "lossless" to lossless,
        "locked" to locked,
        "lock_level" to lockLevel,
        "bitrate_kbps" to (bitrateKbps ?: -1L),
        "rssi_dbm" to (rssiDbm ?: Int.MIN_VALUE),
        "lost_per_s" to (lostPerS?.toFloat() ?: -1f),
    )
}
