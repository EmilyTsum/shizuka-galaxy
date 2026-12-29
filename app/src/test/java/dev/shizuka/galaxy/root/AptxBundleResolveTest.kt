// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.DeviceProfile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AptxBundleResolveTest {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private fun stubAptxJson(halKind: String, halPath: String, jniSha: String, halSha: String): String =
        """
        {
          "schema": 1,
          "backend": "samsung-dzif",
          "hal_kind": "$halKind",
          "metadata_va": "0x2000",
          "properties": [{"name": "persist.bluetooth.aptxadaptive", "value": "true"}],
          "apk": {
            "path": "/apex/com.android.bt/app/Bluetooth/Bluetooth.apk",
            "namespaces": ["zygote"],
            "stock_sha256": "0000000000000000000000000000000000000000000000000000000000000000",
            "edits": "bluetooth-apk.json"
          },
          "targets": [
            {
              "key": "jni",
              "path": "/apex/com.android.bt/lib64/libbluetooth_jni.so",
              "namespaces": ["zygote"],
              "stock_sha256": "$jniSha",
              "payload": "aptx-jni.elf",
              "payload_sha256": "0000000000000000000000000000000000000000000000000000000000000001",
              "edits": []
            },
            {
              "key": "hal",
              "path": "$halPath",
              "namespaces": ["init"],
              "stock_sha256": "$halSha",
              "payload": "aptx-hal.elf",
              "payload_sha256": "0000000000000000000000000000000000000000000000000000000000000002",
              "edits": []
            }
          ]
        }
        """.trimIndent()

    private fun profile(id: String, fallbackId: String? = null) = DeviceProfile(
        id = id,
        audioHalService = "vendor.audio-hal-aidl",
        adaptiveType = 4,
        losslessType = 5,
        adaptiveHq = 1L,
        initRateCodes = mapOf(48000 to 1),
        fallbackId = fallbackId,
    )

    private fun populateMultiBundleModule(): File {
        val mod = tmp.newFolder("mod")
        fun writeBundle(id: String, halKind: String, halPath: String, jniSha: String, halSha: String) {
            val d = File(mod, "native/aptx/$id").apply { mkdirs() }
            File(d, "aptx.json").writeText(stubAptxJson(halKind, halPath, jniSha, halSha))
        }
        writeBundle("samsung-sm-s931z-dzif", "seh", BtAudioHal.SEH_LIB, "a".repeat(64), "b".repeat(64))
        writeBundle("samsung-sm-f971b", "aosp", BtAudioHal.AOSP_LIB, "c".repeat(64), "d".repeat(64))
        writeBundle("samsung-scg23", "seh", BtAudioHal.SEH_LIB, "e".repeat(64), "f".repeat(64))
        File(mod, "native/aptx.json").writeText(
            stubAptxJson("seh", BtAudioHal.SEH_LIB, "a".repeat(64), "b".repeat(64)),
        )
        return mod
    }

    @Test
    fun selectsExactProfileBundleForKnownDevices() {
        val mod = populateMultiBundleModule()
        assertEquals(
            "samsung-sm-s931z-dzif",
            AptxFeature.resolveAptxBundle(mod, profile("samsung-sm-s931z-dzif"), BtAudioHal.Kind.SEH).id,
        )
        assertEquals(
            "samsung-sm-f971b",
            AptxFeature.resolveAptxBundle(mod, profile("samsung-sm-f971b", "samsung-sm-s931z-dzif"), BtAudioHal.Kind.AOSP).id,
        )
        assertEquals(
            "samsung-scg23",
            AptxFeature.resolveAptxBundle(mod, profile("samsung-scg23", "samsung-sm-s931z-dzif"), BtAudioHal.Kind.SEH).id,
        )
    }

    @Test
    fun selectsFallbackBundleForExplicitDerivedProfile() {
        val mod = populateMultiBundleModule()
        val s25u = profile("samsung-sm-s938b", fallbackId = "samsung-sm-s931z-dzif")
        val bundle = AptxFeature.resolveAptxBundle(mod, s25u, BtAudioHal.Kind.SEH)
        assertEquals("samsung-sm-s931z-dzif", bundle.id)
        assertEquals(File(mod, "native/aptx/samsung-sm-s931z-dzif"), bundle.dir)
    }

    @Test
    fun genericProfileAutoSelectsByHalKindAndBinarySha() {
        val mod = populateMultiBundleModule()
        val generic = profile("samsung-qcom-generic", fallbackId = "samsung-sm-s931z-dzif")

        // AOSP HAL device -> automatically picks Fold8 AOSP bundle.
        assertEquals(
            "samsung-sm-f971b",
            AptxFeature.resolveAptxBundle(mod, generic, BtAudioHal.Kind.AOSP).id,
        )

        // SEH HAL device with unknown hashes -> prefers fallbackId (S25).
        assertEquals(
            "samsung-sm-s931z-dzif",
            AptxFeature.resolveAptxBundle(mod, generic, BtAudioHal.Kind.SEH, { "9".repeat(64) }, { "8".repeat(64) }).id,
        )

        // SEH HAL device whose stock HAL/JNI matches SCG23 -> prefers SCG23 bundle.
        assertEquals(
            "samsung-scg23",
            AptxFeature.resolveAptxBundle(mod, generic, BtAudioHal.Kind.SEH, { "e".repeat(64) }, { "8".repeat(64) }).id,
        )
        assertEquals(
            "samsung-scg23",
            AptxFeature.resolveAptxBundle(mod, generic, BtAudioHal.Kind.SEH, { "9".repeat(64) }, { "f".repeat(64) }).id,
        )

        // Ambiguous BOTH HAL -> returns fallback so halCompatibilityError refuses to guess.
        assertEquals(
            "samsung-sm-s931z-dzif",
            AptxFeature.resolveAptxBundle(mod, generic, BtAudioHal.Kind.BOTH).id,
        )
    }

    @Test
    fun fallsBackToLegacySingleProfileLayoutWhenBundleDirAbsent() {
        val mod = tmp.newFolder("legacy")
        File(mod, "native").mkdirs()
        File(mod, "native/aptx.json").writeText(
            stubAptxJson("seh", BtAudioHal.SEH_LIB, "a".repeat(64), "b".repeat(64)),
        )
        val bundle = AptxFeature.resolveAptxBundle(mod, profile("samsung-sm-s931z-dzif"), BtAudioHal.Kind.SEH)
        assertNull(bundle.id)
        assertEquals(File(mod, "native"), bundle.dir)
        assertEquals(File(mod, "native/aptx.json"), bundle.file)
    }
}
