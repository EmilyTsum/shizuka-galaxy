// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import java.lang.reflect.InvocationTargetException

/**
 * Makes the audio HAL close and reopen the A2DP stream (design #21) by
 * suspending A2DP for a moment, as Android does around a SCO call. Needs root
 * (audioserver accepts setParameters from uid 0).
 *
 * Checked on the SM-S931Z: during playback the HAL opens a new encoder graph
 * about a second later, the codec setting is unchanged, and the player sees one
 * write gap of about 0.34 s. Re-submitting the unchanged codec preference does
 * not work: Android treats it as no change and keeps the graph.
 */
object A2dpRestart {
    private val audioSystem by lazy { Class.forName("android.media.AudioSystem") }

    private fun set(keyValues: String): Int = try {
        audioSystem.getMethod("setParameters", String::class.java).invoke(null, keyValues) as Int
    } catch (e: InvocationTargetException) {
        throw (e.cause ?: e)
    }

    /** Audio mode (0 = normal). Skip restarts during calls, which own A2DP suspend. */
    fun phoneState(): Int = runCatching { audioSystem.getMethod("getPhoneState").invoke(null) as Int }.getOrDefault(0)

    /** Suspends A2DP for [holdMs] and always resumes it. Returns the two setParameters statuses. */
    fun restart(holdMs: Long = 100): Pair<Int, Int> {
        var suspended = Int.MIN_VALUE
        var resumed = Int.MIN_VALUE
        try {
            suspended = set("A2dpSuspended=true")
            Thread.sleep(holdMs)
        } finally {
            resumed = set("A2dpSuspended=false")
        }
        return suspended to resumed
    }
}
