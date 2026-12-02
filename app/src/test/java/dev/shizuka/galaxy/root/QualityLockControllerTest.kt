// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.LockMode
import dev.shizuka.galaxy.core.QualityLockSettings
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class QualityLockControllerTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val profile = DeviceProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/device.json").readText())
    private val air6 = "AA:BB:CC:DD:EE:FF"
    private val settings = QualityLockSettings(emptyMap())
        .with(air6.lowercase(), LockMode.HQ96, 5)
        .with(air6, LockMode.LOSSLESS, 3)

    private fun codec(type: Int, rate: Int, specific1: Long = 0, address: String = air6) =
        ActiveCodec(address, "Air6", type, rate, 24, specific1)

    private fun line(c: ActiveCodec?) = QualityLockController.decide(profile, c, settings).line

    @Test
    fun picksLevelAndRateCodeForTheCurrentSetting() {
        assertEquals("5 3", line(codec(7, 96000, 4096)))     // Adaptive HQ 96k
        assertEquals("0 1", line(codec(7, 48000, 4096)))     // HQ 48k, not set
        assertEquals("3 2", line(codec(12, 44100)))          // Lossless
    }

    @Test
    fun neverLocksLowLatencyOrUnknownSetups() {
        assertEquals("0 0", line(codec(7, 48000, 8192)))     // Adaptive LL
        assertEquals("0 0", line(codec(13, 48000)))         // aptX LL
        assertEquals("0 0", line(codec(7, 44100, 4096)))     // Adaptive HQ 44.1k: no slot
        assertEquals("0 0", line(codec(0, 44100)))           // SBC
        assertEquals("0 0", line(null))                      // no active device
    }

    @Test
    fun levelsArePerEarbud() {
        assertEquals("0 3", line(codec(7, 96000, 4096, address = "00:11:22:33:44:55")))
    }

    @Test
    fun settingsRoundTripAndOffRemovesEntries() {
        val parsed = QualityLockSettings.parse(settings.toJson().toString())
        assertEquals(settings, parsed)
        val cleared = parsed.with(air6, LockMode.HQ96, 0).with(air6, LockMode.LOSSLESS, 0)
        assertEquals(emptyMap<String, Map<LockMode, Int>>(), cleared.levels)
    }

    @Test
    fun detectsProfileByModel() {
        val props = mapOf("ro.product.model" to "SM-S931Z")
        val moduleDir = File(root, ".") // profiles/ lives at the repo root, as in the module
        assertEquals("samsung-sm-s931z-dzif", DeviceProfile.detect(moduleDir) { props[it] ?: "" }?.id)
        assertEquals(null, DeviceProfile.detect(moduleDir) { "" })
    }
}
