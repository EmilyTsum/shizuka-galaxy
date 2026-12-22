// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.numbers
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * The A2DP codec as separate settings (codec, mode, sample rate, bit depth)
 * instead of one long list of every combination. Changing one field keeps the
 * others where the earbuds allow it and moves them to the nearest value
 * offered where not, so every pick is one valid codec switch.
 */
internal object A2dpCodecs {
    const val ADAPTIVE = "adaptive"
    const val LOSSLESS = "lossless"
    const val HQ = "hq"
    const val LL = "ll"

    /** What the earbuds offer for one codec family; newest-first (highest) order. */
    class Caps(val rates: List<Int>, val bits: List<Int>)

    /** One codec setting, in the CLI's words (`shizuka codec <family> <mode> <rate> <bits>`). */
    data class Setting(val family: String, val mode: String, val rate: Int, val bits: Int)

    /**
     * aptX Adaptive at the rates and depths the earbuds offer, and aptX
     * Lossless, which is 44.1 kHz / 16 bit only, when they offer that.
     */
    fun offered(dev: JSONObject): Map<String, Caps> {
        val list = dev.optJSONArray("choices") ?: return emptyMap()
        val out = linkedMapOf<String, Caps>()
        for (i in 0 until list.length()) {
            val c = list.optJSONObject(i) ?: continue
            val rates = c.optJSONArray("sample_rates_hz").numbers().mapNotNull { it?.toInt() }.distinct().sortedDescending()
            val bits = c.optJSONArray("bits_per_sample").numbers().mapNotNull { it?.toInt() }.distinct().sortedDescending()
            if (rates.isEmpty() || bits.isEmpty()) continue
            when (c.optString("family")) {
                ADAPTIVE -> out[ADAPTIVE] = Caps(rates, bits)
                LOSSLESS -> if (44100 in rates && 16 in bits) out[LOSSLESS] = Caps(listOf(44100), listOf(16))
            }
        }
        return out
    }

    /** The active codec as a [Setting], or null when it is not aptX Adaptive or Lossless (SBC, AAC, …). */
    fun current(dev: JSONObject): Setting? {
        val rate = dev.optInt("sample_rate_hz")
        val bits = dev.optInt("bits_per_sample")
        return when (dev.optInt("codec_type", -1)) {
            CodecLabels.APTX_LOSSLESS -> Setting(LOSSLESS, HQ, rate, bits)
            CodecLabels.APTX_ADAPTIVE -> Setting(ADAPTIVE, if (dev.optLong("codec_specific1") == CodecLabels.APTX_ADAPTIVE_LL) LL else HQ, rate, bits)
            else -> null
        }
    }

    /**
     * [from] with the given fields changed, kept to what [offered] allows: a
     * rate the codec lacks becomes the nearest one offered (the higher on a
     * tie), and the depth is its highest unless the same codec keeps one it
     * offers (Lossless's 16 bit is not carried over to Adaptive). From a non-aptX codec it
     * starts at aptX Adaptive HQ at the highest rate and depth. Null when the
     * codec is not offered at all.
     */
    fun change(
        offered: Map<String, Caps>, from: Setting?,
        family: String? = null, mode: String? = null, rate: Int? = null, bits: Int? = null,
        allowLl: Boolean = true,
        llMaxRateHz: Int? = null,
    ): Setting? {
        val f = family ?: from?.family ?: offered.keys.firstOrNull() ?: return null
        val caps = offered[f] ?: return null
        val m = if (f == LOSSLESS || !allowLl) HQ else mode ?: from?.mode?.takeIf { from.family == ADAPTIVE } ?: HQ
        val llLimited = f == ADAPTIVE && m == LL && llMaxRateHz != null
        val returnFromLl = f == ADAPTIVE && m == HQ && from?.family == ADAPTIVE && from.mode == LL
        val returnFromLossless = f == ADAPTIVE && from?.family == LOSSLESS
        val wantRate = when {
            llLimited -> llMaxRateHz!!
            returnFromLl || returnFromLossless -> caps.rates.first()
            else -> rate ?: from?.rate ?: caps.rates.first()
        }
        val r = wantRate.takeIf { it in caps.rates }
            ?: caps.rates.minWith(compareBy<Int> { abs(it - wantRate) }.thenByDescending { it })
        val wantBits = when {
            llLimited -> 24
            returnFromLl || returnFromLossless -> caps.bits.first()
            else -> bits ?: from?.takeIf { it.family == f }?.bits
        }
        val b = wantBits?.takeIf { it in caps.bits } ?: caps.bits.first()
        return Setting(f, m, r, b)
    }

    fun familyLabel(context: Context, family: String) =
        context.getString(if (family == LOSSLESS) R.string.codec_lossless else R.string.codec_adaptive)

    fun modeLabel(context: Context, mode: String) =
        context.getString(if (mode == LL) R.string.codec_mode_ll else R.string.codec_mode_hq)

    fun rateLabel(rate: Int) = "${CodecLabels.khz(rate)} kHz"

    fun bitsLabel(bits: Int) = "$bits bit"

    /** "aptX Adaptive HQ · 96 kHz / 24 bit", for a switch the helper reports. */
    fun targetLabel(context: Context, sw: JSONObject): String {
        val family = sw.optString("family")
        val name = if (family == ADAPTIVE) "aptX Adaptive ${sw.optString("mode").uppercase(Locale.ROOT)}" else familyLabel(context, family)
        return "$name · ${rateLabel(sw.optInt("sample_rate_hz"))} / ${bitsLabel(sw.optInt("bits_per_sample"))}"
    }
}
