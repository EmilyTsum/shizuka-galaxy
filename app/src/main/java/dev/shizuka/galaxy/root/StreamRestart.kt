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
    const val A2DP_HOLD_MS = 300L
    /**
     * LE Audio bilateral CIS teardown + ASCS release takes ~450 ms on SM-S931Z;
     * holding 800 ms ensures both L and R ASEs are fully idle before reopening.
     */
    const val LE_AUDIO_HOLD_MS = 800L

    private val audioSystem by lazy { Class.forName("android.media.AudioSystem") }

    private fun set(keyValues: String): Int = try {
        audioSystem.getMethod("setParameters", String::class.java).invoke(null, keyValues) as Int
    } catch (e: InvocationTargetException) {
        throw (e.cause ?: e)
    }

    /** Audio mode (0 = normal). Skip restarts during calls, which own the suspend. */
    fun phoneState(): Int = runCatching { audioSystem.getMethod("getPhoneState").invoke(null) as Int }.getOrDefault(0)

    /**
     * Suspends the stream ([key]) for [holdMs], optionally running [whileSuspended] mid-suspend
     * (after teardown settles and before resume), and always resumes it.
     */
    fun restart(
        holdMs: Long? = null,
        key: String = A2DP,
        whileSuspended: (() -> Unit)? = null,
    ): Pair<Int, Int> {
        val hold = holdMs ?: if (key == LE_AUDIO) LE_AUDIO_HOLD_MS else A2DP_HOLD_MS
        var suspended = Int.MIN_VALUE
        var resumed = Int.MIN_VALUE
        var primaryErr: Throwable? = null
        try {
            suspended = set("$key=true")
            if (whileSuspended != null) {
                val preMs = hold / 2
                if (preMs > 0) Thread.sleep(preMs)
                whileSuspended()
                val postMs = hold - preMs
                if (postMs > 0) Thread.sleep(postMs)
            } else {
                Thread.sleep(hold)
            }
        } catch (t: Throwable) {
            primaryErr = t
            throw t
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
            if (lastErr != null) {
                if (primaryErr != null) primaryErr.addSuppressed(lastErr) else throw lastErr
            }
        }
        return suspended to resumed
    }
}
