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
    /** Base profile directory to consult for shared profile definitions when [id] is generic. */
    val fallbackId: String? = null,
    /** Whether the aptX Adaptive LL mode is exposed for this device (false for AOSP HAL Fold8). */
    val aptxLlSupported: Boolean = true,
    /** Upper bound for aptX Adaptive LL sample rate, or null for the legacy unrestricted UI. */
    val aptxLlMaxRateHz: Int? = null,
    /** Whether quality lock supports the aptX Lossless selection (disabled on Fold8 for now). */
    val qualityLockLossless: Boolean = true,
    /** Whether quality lock is supported at all on this device profile. */
    val qualityLockSupported: Boolean = true,
) {
    /** Resolves a profile file under `profiles/<id>/` with fallback to `profiles/<fallbackId>/`. */
    fun file(moduleDir: File, name: String): File {
        val own = File(moduleDir, "profiles/$id/$name")
        if (own.isFile || fallbackId == null) return own
        return File(moduleDir, "profiles/$fallbackId/$name")
    }

    /** Which quality-lock slot a codec configuration uses, or null if it is never locked. */
    fun modeOf(c: ActiveCodec): LockMode? = when {
        !qualityLockSupported -> null
        c.type == losslessType && c.sampleRateHz == 44100 -> if (qualityLockLossless) LockMode.LOSSLESS else null
        c.type == adaptiveType && c.specific1 == adaptiveHq && c.sampleRateHz == 96000 -> LockMode.HQ96
        c.type == adaptiveType && c.specific1 == adaptiveHq && c.sampleRateHz == 48000 -> LockMode.HQ48
        else -> null
    }

    /** Codecs whose INIT the hook sees (encoder 0x43fb): aptX Adaptive (HQ and LL) and Lossless. */
    fun hookSees(c: ActiveCodec): Boolean = c.type == adaptiveType || c.type == losslessType

    companion object {
        const val GENERIC_QCOM_ID = "samsung-qcom-generic"
        private const val DEFAULT_FALLBACK_ID = "samsung-sm-s931z-dzif"
        private val NON_QCOM_TOKENS = listOf("exynos", "mediatek", "tensor", "s5e", "mtk", "google", "samsung")
        private val NON_QCOM_BOARD_REGEX = Regex("^(mt|gs)[0-9].*|^zuma.*")

        private fun isNonSnapdragonValue(raw: String): Boolean {
            val v = raw.trim().lowercase(java.util.Locale.ROOT)
            if (v.isEmpty()) return false
            return NON_QCOM_TOKENS.any { v.contains(it) } || NON_QCOM_BOARD_REGEX.matches(v)
        }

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
                initRateCodes = rates.keys().asSequence().mapNotNull { k ->
                    val rate = k.toIntOrNull() ?: return@mapNotNull null
                    val code = rates.intOrNull(k) ?: return@mapNotNull null
                    rate to code
                }.toMap(),
                aptxLlSupported = j.optBoolean("aptx_ll_supported", true),
                aptxLlMaxRateHz = j.optInt("aptx_ll_max_rate_hz", 0).takeIf { it > 0 },
                qualityLockLossless = j.optBoolean("quality_lock_lossless", true),
                qualityLockSupported = j.optBoolean("quality_lock_supported", true),
            )
        }

        /**
         * Picks the profile whose match properties equal this device's, or falls
         * back to a generic Snapdragon Samsung Galaxy profile when the device is
         * a Qualcomm-based Samsung phone so dynamic features work across models
         * and firmware updates.
         */
        fun detect(
            moduleDir: File,
            property: (String) -> String = RootFiles::systemProperty,
        ): DeviceProfile? = detect(moduleDir, property) { File(it).isFile }

        fun detect(
            moduleDir: File,
            property: (String) -> String,
            fileExists: (String) -> Boolean,
        ): DeviceProfile? {
            val dirs = File(moduleDir, "profiles").listFiles()?.sortedBy { it.name }.orEmpty()
            for (dir in dirs) {
                val f = File(dir, "device.json")
                if (!f.isFile) continue
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
                val match = json.optJSONObject("match") ?: continue
                if (match.length() == 0) continue
                val matched = runCatching {
                    match.keys().asSequence().all { k ->
                        matchesRule(property(k), match.opt(k))
                    }
                }.getOrDefault(false)
                if (matched) {
                    runCatching { parse(text) }.getOrNull()?.let { parsed ->
                        val fallback = resolveFallbackId(moduleDir).takeIf { it != parsed.id }
                        return parsed.copy(fallbackId = fallback)
                    }
                }
            }
            return detectGenericQcom(moduleDir, property, fileExists)
        }

        private fun matchesPattern(actual: String, pattern: String): Boolean =
            if (pattern.endsWith("*")) actual.startsWith(pattern.dropLast(1)) else actual == pattern

        private fun matchesRule(actual: String, rule: Any?): Boolean = when (rule) {
            is String -> matchesPattern(actual, rule)
            is org.json.JSONArray -> (0 until rule.length()).any { i ->
                val item = rule.opt(i) as? String ?: return@any false
                matchesPattern(actual, item)
            }
            else -> false
        }

        private fun resolveFallbackId(moduleDir: File): String? {
            if (File(moduleDir, "profiles/$DEFAULT_FALLBACK_ID/device.json").isFile) return DEFAULT_FALLBACK_ID
            return File(moduleDir, "profiles").listFiles()
                ?.sortedBy { it.name }
                ?.firstOrNull { File(it, "device.json").isFile }
                ?.name
        }

        private fun detectGenericQcom(
            moduleDir: File,
            property: (String) -> String,
            fileExists: (String) -> Boolean,
        ): DeviceProfile? {
            if (!property("ro.product.manufacturer").equals("samsung", ignoreCase = true)) return null
            // Reject Exynos / MediaTek / Tensor / Samsung-SoC Galaxies even if a Qualcomm radio chip is present.
            val socVendor = property("ro.soc.manufacturer").trim().lowercase(java.util.Locale.ROOT)
            if (isNonSnapdragonValue(socVendor)) return null
            if (listOf("ro.board.platform", "ro.soc.model", "ro.hardware").any { isNonSnapdragonValue(property(it)) }) {
                return null
            }
            val isQcom = socVendor == "qti" ||
                socVendor.contains("qualcomm") ||
                property("ro.hardware").equals("qcom", ignoreCase = true) ||
                property("persist.vendor.qcom.bluetooth.soc").isNotEmpty() ||
                property("ro.hardware.egl").equals("adreno", ignoreCase = true) ||
                fileExists("/proc/1/root/vendor/lib64/libar-gsl.so") ||
                fileExists("/vendor/lib64/libar-gsl.so")
            if (!isQcom) return null
            val audioHal = when {
                property("init.svc.vendor.audio-hal-aidl").isNotEmpty() -> "vendor.audio-hal-aidl"
                property("init.svc.vendor.audio-hal").isNotEmpty() -> "vendor.audio-hal"
                else -> "vendor.audio-hal-aidl"
            }
            val fallback = resolveFallbackId(moduleDir)
            return DeviceProfile(
                id = GENERIC_QCOM_ID,
                audioHalService = audioHal,
                adaptiveType = 7,
                losslessType = 12,
                adaptiveHq = 4096L,
                initRateCodes = mapOf(44100 to 2, 48000 to 1, 96000 to 3),
                fallbackId = fallback,
            )
        }
    }
}
