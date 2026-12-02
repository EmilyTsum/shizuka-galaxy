// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import org.json.JSONObject

/** The codec currently configured for the active A2DP device. */
data class ActiveCodec(
    val address: String,
    val name: String?,
    val type: Int,
    val sampleRateHz: Int,
    val bitsPerSample: Int,
    val specific1: Long,
    /** What the earbuds offer, as Android lists it (selectable capabilities). */
    val choices: List<CodecChoice> = emptyList(),
    /** Whether Android reports active A2DP audio playback to this device. */
    val playing: Boolean = false,
)

/** One selectable codec: family ("adaptive", "lossless" or the codec's name) and its rates and bit depths. */
data class CodecChoice(val family: String, val rates: List<Int>, val bits: List<Int>)

/** profiles/<id>/device.json: device-specific codec IDs and INIT rate codes. */
data class DeviceProfile(
    val id: String,
    val audioHalService: String,
    val adaptiveType: Int,
    val losslessType: Int,
    val adaptiveHq: Long,
    val initRateCodes: Map<Int, Int>,
) {
    /** Which quality-lock slot a codec configuration uses, or null if it is never locked. */
    fun modeOf(c: ActiveCodec): LockMode? = when {
        c.type == losslessType && c.sampleRateHz == 44100 -> LockMode.LOSSLESS
        c.type == adaptiveType && c.specific1 == adaptiveHq && c.sampleRateHz == 96000 -> LockMode.HQ96
        c.type == adaptiveType && c.specific1 == adaptiveHq && c.sampleRateHz == 48000 -> LockMode.HQ48
        else -> null
    }

    /** Codecs whose INIT the hook sees (encoder 0x43fb): aptX Adaptive (HQ and LL) and Lossless. */
    fun hookSees(c: ActiveCodec): Boolean = c.type == adaptiveType || c.type == losslessType

    companion object {
        fun parse(text: String): DeviceProfile {
            val j = JSONObject(text)
            require(j.getInt("schema") == 1) { "unsupported device profile schema" }
            val types = j.getJSONObject("codec_types")
            val rates = j.getJSONObject("init_rate_codes")
            return DeviceProfile(
                id = j.getString("id"),
                audioHalService = j.getString("audio_hal_service"),
                adaptiveType = types.getInt("aptx_adaptive"),
                losslessType = types.getInt("aptx_lossless"),
                adaptiveHq = j.getJSONObject("aptx_adaptive_specific1").getLong("hq"),
                initRateCodes = rates.keys().asSequence().associate { it.toInt() to rates.getInt(it) },
            )
        }

        /** Picks the profile whose match properties equal this device's. */
        fun detect(moduleDir: File, property: (String) -> String = RootFiles::systemProperty): DeviceProfile? {
            val dirs = File(moduleDir, "profiles").listFiles()?.sortedBy { it.name } ?: return null
            for (dir in dirs) {
                val f = File(dir, "device.json")
                if (!f.isFile) continue
                val match = JSONObject(f.readText()).optJSONObject("match") ?: continue
                if (match.keys().asSequence().all { property(it) == match.getString(it) }) return parse(f.readText())
            }
            return null
        }
    }
}
