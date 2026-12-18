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

    fun name(context: Context, codecType: Int, specific1: Long): String = when (codecType) {
        LE_AUDIO -> "LE Audio"
        QLEA -> "aptX Adaptive LE"
        0 -> "SBC"
        1 -> "AAC"
        2 -> "aptX"
        3 -> "aptX HD"
        4 -> "LDAC"
        5 -> "LC3"
        6 -> "Opus"
        7 -> when (specific1) {
            4096L -> "aptX Adaptive HQ"
            8192L -> "aptX Adaptive LL"
            else -> "aptX Adaptive"
        }
        12 -> "aptX Lossless"
        13 -> "aptX Low Latency"
        else -> context.getString(R.string.codec_unknown, codecType)
    }

    fun khz(rateHz: Int): String =
        if (rateHz % 1000 == 0) "${rateHz / 1000}" else "%.1f".format(Locale.ROOT, rateHz / 1000.0)
}
