// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import java.lang.reflect.InvocationTargetException

/**
 * Makes the audio HAL close and reopen a Bluetooth stream by suspending it
 * for a moment, as Android does around a SCO call. Needs root (audioserver
 * accepts setParameters from uid 0).
 *
 * A2DP (design #21), checked on the SM-S931Z: during playback the HAL opens a
 * new encoder graph about a second later, the codec setting is unchanged, and
 * the player sees one write gap of about 0.34 s. Re-submitting the unchanged
 * codec preference does not work: Android treats it as no change and keeps the
 * graph.
 *
 * LE Audio: `LeAudioSuspended` does the same for the LE stream; the aptX
 * Adaptive LE encoder is created again within about a second and reads
 * aptxble-config.cfg anew, so a quality change applies during playback.
 */
object StreamRestart {
    const val A2DP = "A2dpSuspended"
    const val LE_AUDIO = "LeAudioSuspended"

    private val audioSystem by lazy { Class.forName("android.media.AudioSystem") }

    private fun set(keyValues: String): Int = try {
        audioSystem.getMethod("setParameters", String::class.java).invoke(null, keyValues) as Int
    } catch (e: InvocationTargetException) {
        throw (e.cause ?: e)
    }

    /** Audio mode (0 = normal). Skip restarts during calls, which own the suspend. */
    fun phoneState(): Int = runCatching { audioSystem.getMethod("getPhoneState").invoke(null) as Int }.getOrDefault(0)

    /** Suspends the stream ([key]) for [holdMs] and always resumes it. Returns the two setParameters statuses. */
    fun restart(holdMs: Long = 300, key: String = A2DP): Pair<Int, Int> {
        var suspended = Int.MIN_VALUE
        var resumed = Int.MIN_VALUE
        try {
            suspended = set("$key=true")
            Thread.sleep(holdMs)
        } finally {
            var lastErr: Throwable? = null
            for (attempt in 0 until 3) {
                try {
                    resumed = set("$key=false")
                    lastErr = null
                    break
                } catch (t: Throwable) {
                    lastErr = t
                    if (attempt < 2) runCatching { Thread.sleep(150) }
                }
            }
            if (lastErr != null) throw lastErr
        }
        return suspended to resumed
    }
}
