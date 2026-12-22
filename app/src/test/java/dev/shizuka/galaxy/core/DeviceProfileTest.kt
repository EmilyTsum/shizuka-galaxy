// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceProfileTest {
    private fun writeProfile(root: File, id: String, matchJson: String) {
        val dir = File(root, "profiles/$id").apply { mkdirs() }
        File(dir, "device.json").writeText(
            """
            {
              "schema": 1,
              "id": "$id",
              "match": $matchJson,
              "audio_hal_service": "vendor.audio-hal-aidl",
              "codec_types": { "aptx_adaptive": 7, "aptx_lossless": 12 },
              "aptx_adaptive_specific1": { "hq": 4096 },
              "init_rate_codes": { "44100": 2, "48000": 1, "96000": 3 }
            }
            """.trimIndent(),
        )
    }

    @Test
    fun matchesExactWildcardAndArrayRules() {
        val root = Files.createTempDirectory("device-profile-test").toFile()
        try {
            writeProfile(root, "samsung-sm-s931z-dzif", """{"ro.product.model": "SM-S931Z"}""")
            writeProfile(root, "samsung-s24-family", """{"ro.product.model": "SM-S92*"}""")
            writeProfile(root, "samsung-s23-select", """{"ro.product.model": ["SM-S911B", "SM-S918B"]}""")
            File(root, "profiles/samsung-sm-s931z-dzif/qhs.json").writeText("{}")

            val exact = DeviceProfile.detect(root, property = { if (it == "ro.product.model") "SM-S931Z" else "" })
            assertEquals("samsung-sm-s931z-dzif", exact?.id)

            val wild = DeviceProfile.detect(root, property = { if (it == "ro.product.model") "SM-S928B" else "" })
            assertEquals("samsung-s24-family", wild?.id)
            assertEquals("samsung-sm-s931z-dzif", wild?.fallbackId)
            assertEquals(File(root, "profiles/samsung-sm-s931z-dzif/qhs.json"), wild?.file(root, "qhs.json"))

            val arr = DeviceProfile.detect(root, property = { if (it == "ro.product.model") "SM-S918B" else "" })
            assertEquals("samsung-s23-select", arr?.id)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fallsBackToGenericQcomForOtherSnapdragonGalaxies() {
        val root = Files.createTempDirectory("device-profile-generic").toFile()
        try {
            writeProfile(root, "samsung-sm-s931z-dzif", """{"ro.product.model": "SM-S931Z"}""")
            val props = mapOf(
                "ro.product.manufacturer" to "samsung",
                "ro.product.model" to "SM-F956B",
                "ro.hardware" to "qcom",
                "init.svc.vendor.audio-hal-aidl" to "running",
            )
            val detected = DeviceProfile.detect(root, property = { props[it].orEmpty() }, fileExists = { false })
            assertNotNull(detected)
            assertEquals(DeviceProfile.GENERIC_QCOM_ID, detected!!.id)
            assertEquals("samsung-sm-s931z-dzif", detected.fallbackId)

            val nonSamsung = DeviceProfile.detect(
                root,
                property = { if (it == "ro.product.manufacturer") "Google" else "qcom" },
                fileExists = { false },
            )
            assertNull(nonSamsung)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsExynosAndMediaTekGalaxiesEvenWithQcomRadio() {
        val root = Files.createTempDirectory("device-profile-non-qcom").toFile()
        try {
            writeProfile(root, "samsung-sm-s931z-dzif", """{"ro.product.model": "SM-S931Z"}""")

            val exynos = mapOf(
                "ro.product.manufacturer" to "samsung",
                "ro.soc.manufacturer" to "Samsung",
                "ro.board.platform" to "s5e9945",
                "persist.vendor.qcom.bluetooth.soc" to "hamilton",
            )
            assertNull(DeviceProfile.detect(root, property = { exynos[it].orEmpty() }, fileExists = { false }))

            val mediatek = mapOf(
                "ro.product.manufacturer" to "samsung",
                "ro.board.platform" to "mt6895",
                "persist.vendor.qcom.bluetooth.soc" to "hamilton",
            )
            assertNull(DeviceProfile.detect(root, property = { mediatek[it].orEmpty() }, fileExists = { false }))

            val qtiOnly = mapOf(
                "ro.product.manufacturer" to "samsung",
                "ro.soc.manufacturer" to "QTI",
            )
            val detected = DeviceProfile.detect(root, property = { qtiOnly[it].orEmpty() }, fileExists = { false })
            assertNotNull(detected)
            assertEquals(DeviceProfile.GENERIC_QCOM_ID, detected!!.id)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fold8ProfileLimitsAptxLlTo48k() {
        val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
        val profile = DeviceProfile.parse(File(root, "profiles/samsung-sm-f971b/device.json").readText())
        org.junit.Assert.assertTrue(profile.aptxLlSupported)
        assertEquals(48000, profile.aptxLlMaxRateHz)
        assertNull(profile.modeOf(ActiveCodec("AA", null, 12, 44100, 16, 0)))
        assertNull(profile.modeOf(ActiveCodec("AA", null, 7, 96000, 24, 4096)))
        val s25 = DeviceProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/device.json").readText())
        org.junit.Assert.assertTrue(s25.aptxLlSupported)
        assertNull(s25.aptxLlMaxRateHz)
        assertEquals(LockMode.LOSSLESS, s25.modeOf(ActiveCodec("AA", null, 12, 44100, 16, 0)))
    }
}
