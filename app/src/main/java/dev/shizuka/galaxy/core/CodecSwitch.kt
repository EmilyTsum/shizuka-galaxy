// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.util.Locale
import org.json.JSONObject

/**
 * One codec switch at a time.
 *
 * Android applies a codec preference asynchronously, and the A2DP stream and
 * the DSP graph restart behind it. Asking again before that has finished is
 * what hung the audio HAL on SM-S931Z (twice, each time a second switch
 * arrived while the first one was still settling), so a new request is refused
 * until the previous one has shown up in the active codec (or timed out) and
 * the stream has had [SETTLE_MS] to come back.
 */
class CodecSwitch(private val profile: DeviceProfile) {
    data class Target(val family: String, val mode: String, val rateHz: Int, val bits: Int) {
        override fun toString() = "$family ${if (family == "adaptive") "$mode " else ""}$rateHz/$bits"
    }

    enum class State { PENDING, DONE, FAILED }

    var target: Target? = null
        private set
    var state: State? = null
        private set
    private var requestedAddress: String? = null
    private var requestedAt = 0L
    private var requestedWallMs = 0L
    private var finishedAt = 0L

    /** Why [t] is never asked for on this device, or null. */
    fun unsupported(t: Target): String? = when {
        t.family !in setOf("adaptive", "lossless") -> "unknown codec family '${t.family}'"
        t.family == "adaptive" && t.mode !in setOf("hq", "ll") -> "unknown aptX Adaptive mode '${t.mode}'"
        t.family == "adaptive" && t.mode == "ll" && !profile.aptxLlSupported ->
            "aptX Adaptive LL is not supported on this device"
        t.family == "adaptive" && t.mode == "ll" && profile.aptxLlMaxRateHz != null &&
            (t.rateHz != profile.aptxLlMaxRateHz || t.bits != 24) ->
            "aptX Adaptive LL requires ${profile.aptxLlMaxRateHz} Hz / 24 bit on this device"
        t.family == "lossless" && t.mode != "hq" -> "unknown aptX Lossless mode '${t.mode}'"
        t.rateHz <= 0 -> "invalid sample rate ${t.rateHz}"
        t.bits <= 0 -> "invalid bits per sample ${t.bits}"
        else -> null
    }

    /** True while the stream is settling after a completed switch (never after FAILED). */
    fun isSettling(now: Long): Boolean =
        state == State.DONE && now - finishedAt in 0 until SETTLE_MS

    /** Why a request cannot be made at [now] (elapsed ms), or null. */
    fun busy(now: Long): String? = when {
        state == State.PENDING -> "still switching to $target"
        isSettling(now) -> "the stream is still restarting after the last switch"
        else -> null
    }

    fun requested(t: Target, now: Long, wallMs: Long, address: String? = null) {
        target = t
        state = State.PENDING
        requestedAddress = address
        requestedAt = now
        requestedWallMs = wallMs
    }

    fun start(t: Target, now: Long, wallMs: Long, address: String? = null) =
        requested(t, now, wallMs, address)

    fun matches(c: ActiveCodec, t: Target): Boolean =
        c.sampleRateHz == t.rateHz && c.bitsPerSample == t.bits && when (t.family) {
            "lossless" -> c.type == profile.losslessType
            "adaptive" -> c.type == profile.adaptiveType && c.specific1 == if (t.mode == "ll") ADAPTIVE_LL else profile.adaptiveHq
            else -> false
        }

    /**
     * True when switching from [from] to [t] changes only aptX Adaptive's mode
     * (`codecSpecific1`, HQ <-> LL) at the same sample rate and bit depth.
     * Bluetooth restarts its offload AIDL session into `AUDIO_STATE_STANDBY`
     * without AudioPolicyManager reopening the A2DP output (encoding/rate/depth
     * did not change), leaving audio silent until `A2dpSuspended` is cycled.
     */
    fun isModeOnlyChange(from: ActiveCodec?, t: Target): Boolean {
        if (from == null || t.family != "adaptive") return false
        val targetSpec1 = if (t.mode == "ll") ADAPTIVE_LL else profile.adaptiveHq
        return from.type == profile.adaptiveType &&
            from.sampleRateHz == t.rateHz &&
            from.bitsPerSample == t.bits &&
            from.specific1 != targetSpec1
    }

    /** Follows a pending switch; returns the new state when it finishes now. */
    fun observe(codec: ActiveCodec?, now: Long, address: String? = codec?.address): State? {
        if (state != State.PENDING) return null
        val t = target ?: return null
        val addrMismatch = requestedAddress != null &&
            (address == null || !address.equals(requestedAddress, ignoreCase = true))
        val next = when {
            codec == null || addrMismatch -> State.FAILED
            matches(codec, t) -> State.DONE
            now - requestedAt >= TIMEOUT_MS -> State.FAILED
            else -> return null
        }
        state = next
        finishedAt = now
        return next
    }

    /** Stable between changes (no clocks that tick), so status.json is not rewritten every second. */
    fun toJson(nowMs: Long = Long.MIN_VALUE): JSONObject? {
        val t = target ?: return null
        return JSONObject()
            .put("family", t.family).put("mode", t.mode)
            .put("sample_rate_hz", t.rateHz).put("bits_per_sample", t.bits)
            .put("state", state?.name?.lowercase(Locale.ROOT))
            .put("settling", nowMs != Long.MIN_VALUE && isSettling(nowMs))
            .put("requested_ms", requestedWallMs)
    }

    companion object {
        /** Lossless target for [codec] when its earbud offers it and it is not already playing Lossless. */
        fun autoLosslessTarget(codec: ActiveCodec, losslessType: Int): Target? {
            if (codec.type == losslessType) return null
            val lossless = codec.choices.firstOrNull { it.family == "lossless" } ?: return null
            val rate = if (44100 in lossless.rates) 44100 else lossless.rates.firstOrNull() ?: return null
            val bits = if (16 in lossless.bits) 16 else lossless.bits.firstOrNull() ?: return null
            return Target("lossless", "hq", rate, bits)
        }
        const val TIMEOUT_MS = 15_000L
        const val SETTLE_MS = 5_000L
        const val ADAPTIVE_LL = 8192L
    }
}
