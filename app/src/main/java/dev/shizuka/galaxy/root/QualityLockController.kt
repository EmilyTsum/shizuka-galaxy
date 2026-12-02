// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.LockMode
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.QualityLockSettings
import dev.shizuka.galaxy.core.RootFiles
import java.io.File

/**
 * Turns (active codec, settings) into the HAL control line "<level> <rate code>"
 * (design #9): one level for the current setting plus the INIT rate code the
 * HAL must see before it sends SET_CFG.
 */
class QualityLockController(
    private val profile: DeviceProfile,
    private val controlFile: File = File(Paths.HAL_DIR, "quality_lock"),
) {
    data class Decision(val mode: LockMode?, val level: Int, val rateCode: Int) {
        val line get() = "$level $rateCode"
    }

    private var written: String? = null

    fun decide(codec: ActiveCodec?, settings: QualityLockSettings): Decision =
        decide(profile, codec, settings)

    /** Writes the control file when the line changes (or always with [force]). Returns true if it wrote. */
    fun apply(decision: Decision, force: Boolean = false): Boolean {
        val text = decision.line + "\n"
        if (!force && text == written && controlFile.isFile) return false
        RootFiles.ensureDir(controlFile.parentFile!!, 0b111_101_000, RootFiles.AUDIO_GID, RootFiles.AUDIO_DATA_LABEL)
        RootFiles.writeAtomic(controlFile, text, 0b110_100_000, RootFiles.AUDIO_GID, RootFiles.AUDIO_DATA_LABEL)
        written = text
        return true
    }

    companion object {
        fun decide(profile: DeviceProfile, codec: ActiveCodec?, settings: QualityLockSettings): Decision {
            val mode = codec?.let(profile::modeOf) ?: return Decision(null, 0, 0)
            val rate = profile.initRateCodes[codec.sampleRateHz] ?: return Decision(mode, 0, 0)
            return Decision(mode, settings.level(codec.address, mode), rate)
        }
    }
}
