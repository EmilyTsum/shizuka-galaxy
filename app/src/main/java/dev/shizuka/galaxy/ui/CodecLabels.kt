// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import dev.shizuka.galaxy.R
import java.util.Locale

/** Shared display formatting for Bluetooth A2DP codecs and sample rates. */
internal object CodecLabels {
    /** Not A2DP codec types: LE Audio of unknown codec, and aptX Adaptive LE (QLEA). */
    const val LE_AUDIO = 0x10000
    const val QLEA = 0x10001

    /** A2DP codec type and codecSpecific1 constants for Qualcomm aptX Adaptive / Lossless. */
    const val APTX_ADAPTIVE = 7
    const val APTX_LOSSLESS = 12
    const val APTX_ADAPTIVE_HQ = 4096L
    const val APTX_ADAPTIVE_LL = 8192L

    fun name(context: Context, codecType: Int, specific1: Long): String = when (codecType) {
        LE_AUDIO -> "LE Audio"
        QLEA -> "aptX Adaptive LE"
        0 -> "SBC"
        1 -> "AAC"
        2 -> "aptX"
        3 -> "aptX HD"
        4 -> "LDAC"
        5 -> if (specific1 == APTX_ADAPTIVE_LL) "LC3 LL" else "LC3"
        6 -> "Opus"
        APTX_ADAPTIVE -> when (specific1) {
            APTX_ADAPTIVE_HQ -> "aptX Adaptive HQ"
            APTX_ADAPTIVE_LL -> "aptX Adaptive LL"
            else -> "aptX Adaptive"
        }
        APTX_LOSSLESS -> "aptX Lossless"
        13 -> "aptX Low Latency"
        else -> context.getString(R.string.codec_unknown, codecType)
    }

    fun khz(rateHz: Int): String =
        if (rateHz % 1000 == 0) "${rateHz / 1000}" else "%.1f".format(Locale.ROOT, rateHz / 1000.0)
}
