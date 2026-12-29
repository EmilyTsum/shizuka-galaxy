// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import dev.shizuka.galaxy.core.DeviceProfile
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class QhsProfileTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val profile = QhsProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/qhs.json").readText())

    /** Needs SHIZUKA_STOCK_NVM pointing at the DZIF hmtnv20.b39; skipped otherwise. */
    @Test
    fun patchesTheStockNvm() {
        val nvm = System.getenv("SHIZUKA_STOCK_NVM")?.let(::File)
        assumeTrue("SHIZUKA_STOCK_NVM not set", nvm?.isFile == true)
        val out = profile.patch(nvm!!.readBytes())
        assertEquals(profile.patchedSha256, QhsProfile.sha256(out))
    }

    @Test(expected = PatchException::class)
    fun refusesOtherFiles() {
        profile.patch(ByteArray(8192))
    }

    private fun reply(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test
    fun readsFeatureBits() {
        val on = profile.features(reply(0, 25, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0xfc, 0x31))
        assertEquals(profile.enabledHex, on.hex)
        assertEquals(true, on.qhsOn)
        val off = profile.features(reply(0, 25, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0xcc, 0x31))
        assertEquals(profile.disabledHex, off.hex)
        assertEquals(false, off.qhsOn)
        val bad = profile.features(reply(0x01))
        assertFalse(bad.valid)
        assertEquals(1, bad.status)
        assertNull(profile.features(reply(0, 26, 0, 1, 0, 1, 2, 3, 4, 5)).hex)
        assertTrue(on.valid)
    }

    @Test
    fun readsHastingsFeatureBits() {
        val hastings = QhsProfile.parse(File(root, "profiles/samsung-scg23/qhs.json").readText())
        assertTrue(hastings.controllerReadback)
        assertEquals("1c7d7f3c21", hastings.enabledHex)
        val on = hastings.features(reply(0, 0x13, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0x3c, 0x21))
        assertTrue(on.valid)
        assertEquals("1c7d7f3c21", on.hex)
        assertEquals(true, on.qhsOn)
        val off = hastings.features(reply(0, 0x13, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0x0c, 0x21))
        assertEquals(false, off.qhsOn)
        assertNull(hastings.features(reply(0, 0x14, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0x3c, 0x21)).hex)
    }

    @Test
    fun enablesQhsByTlvTagOnAnyBoardNvm() {
        fun entry(tag: Int, vararg v: Int): ByteArray {
            val b = ByteBuffer.allocate(12 + v.size).order(ByteOrder.LITTLE_ENDIAN)
            b.putShort(tag.toShort()).putShort(v.size.toShort()).putInt(0).putInt(0)
            v.forEach { b.put(it.toByte()) }
            return b.array()
        }
        fun nvm(vararg es: ByteArray): ByteArray {
            val body = es.fold(ByteArray(0)) { a, e -> a + e }
            val n = body.size
            return byteArrayOf(2, n.toByte(), (n shr 8).toByte(), (n shr 16).toByte()) + body
        }
        val stock = nvm(entry(6, 0xaa), entry(161, 0x02, 0xf0, 0x0f, 0x00), entry(162, 0x00, 0x05, 0x01, 0x00))
        val patched = profile.patch(stock)
        assertArrayEquals(nvm(entry(6, 0xaa), entry(161, 0x03, 0xf0, 0x0f, 0x00), entry(162, 0x01, 0x05, 0x01, 0x00)), patched)
        // Real stock S25 NVM matches profiled patchedSha256 via tag-based patching too.
        val real = System.getenv("SHIZUKA_STOCK_NVM")?.let(::File)
        if (real?.isFile == true) {
            assertEquals(profile.patchedSha256, QhsProfile.sha256(QualcommNvm.enableQhs(real.readBytes())))
        }
    }

    @Test
    fun enablesQhsFromGangesStockZero() {
        fun entry(tag: Int, vararg v: Int): ByteArray {
            val b = ByteBuffer.allocate(12 + v.size).order(ByteOrder.LITTLE_ENDIAN)
            b.putShort(tag.toShort()).putShort(v.size.toShort()).putInt(0).putInt(0)
            v.forEach { b.put(it.toByte()) }
            return b.array()
        }
        fun nvm(vararg es: ByteArray): ByteArray {
            val body = es.fold(ByteArray(0)) { a, e -> a + e }
            val n = body.size
            return byteArrayOf(2, n.toByte(), (n shr 8).toByte(), (n shr 16).toByte()) + body
        }
        val stock = nvm(entry(161, 0x00, 0xf0, 0x0f, 0x00), entry(162, 0x00, 0x05, 0x01, 0x00))
        val patched = QualcommNvm.enableQhs(stock)
        assertArrayEquals(
            nvm(entry(161, 0x03, 0xf0, 0x0f, 0x00), entry(162, 0x01, 0x05, 0x01, 0x00)),
            patched,
        )
    }

    @Test
    fun parsesProfileWithExplicitlyDisabledControllerReadback() {
        val noFeatures = qhsJson().replace(Regex(""",\s*"controller_features":\s*\{[^}]*\}"""), "")
        val p = QhsProfile.parse(noFeatures.replace("\"schema\": 1,", "\"schema\": 1,\n  \"controller_readback\": false,"))
        assertFalse(p.controllerReadback)
        assertEquals(29, p.ocf)
        assertTrue(profile.controllerReadback)
    }

    @Test(expected = PatchException::class)
    fun parseRejectsMissingControllerFeaturesWhenReadbackNotDisabled() {
        QhsProfile.parse(qhsJson().replace(Regex(""",\s*"controller_features":\s*\{[^}]*\}"""), ""))
    }

    @Test
    fun detectsGenericSnapdragonGalaxy() {
        val s25u = DeviceProfile.detect(root, property = { k ->
            when (k) {
                "ro.product.manufacturer" -> "samsung"
                "ro.product.model" -> "SM-S928B"
                "ro.hardware" -> "qcom"
                "init.svc.vendor.audio-hal-aidl" -> "running"
                else -> ""
            }
        }, fileExists = { false })
        assertNotNull(s25u)
        assertEquals(DeviceProfile.GENERIC_QCOM_ID, s25u!!.id)
        assertEquals("vendor.audio-hal-aidl", s25u.audioHalService)
        assertTrue(s25u.file(root, "qhs.json").isFile)

        val exynos = DeviceProfile.detect(root, property = { k ->
            when (k) {
                "ro.product.manufacturer" -> "samsung"
                "ro.product.model" -> "SM-S921B"
                "ro.hardware" -> "s5e9945"
                else -> ""
            }
        }, fileExists = { false })
        assertNull(exynos)
    }

    @Test
    fun detectsGalaxyS25UltraProfileAndFallbackFiles() {
        val s25u = DeviceProfile.detect(root, property = { k ->
            when (k) {
                "ro.product.manufacturer" -> "samsung"
                "ro.product.model" -> "SM-S938B"
                "ro.hardware" -> "qcom"
                "init.svc.vendor.audio-hal-aidl" -> "running"
                else -> ""
            }
        }, fileExists = { false })
        assertNotNull(s25u)
        assertEquals("samsung-sm-s938b", s25u!!.id)
        assertEquals("samsung-sm-s931z-dzif", s25u.fallbackId)
        val qhs = s25u.file(root, "qhs.json")
        val qlea = s25u.file(root, "qlea.json")
        assertEquals(File(root, "profiles/samsung-sm-s931z-dzif/qhs.json"), qhs)
        assertEquals(File(root, "profiles/samsung-sm-s931z-dzif/qlea.json"), qlea)
        assertTrue(qhs.isFile)
        assertTrue(qlea.isFile)
    }

    private fun qhsJson(schema: Int = 1, before: String = "02", after: String = "03", stockSha: String = "00", patchedSha: String = "11") = """
        {
          "schema": $schema,
          "target": "test",
          "stock_sha256": "$stockSha",
          "patched_sha256": "$patchedSha",
          "edits": [{"offset": 0, "before": "$before", "after": "$after"}],
          "firmware": {"path": "/fw", "sha256": "aa"},
          "soc": {"property": "p", "value": "v"},
          "hal_service": "svc",
          "controller_features": {"ocf": 1, "enabled_hex": "aa", "disabled_hex": "bb"}
        }
    """.trimIndent()

    @Test(expected = PatchException::class)
    fun parseRejectsUnsupportedSchemaWithPatchException() {
        QhsProfile.parse(qhsJson(schema = 2))
    }

    @Test(expected = PatchException::class)
    fun parseRejectsOutOfRangeHexByte() {
        QhsProfile.parse(qhsJson(before = "1ff"))
    }

    @Test(expected = PatchException::class)
    fun parseRejectsInvalidHexByte() {
        QhsProfile.parse(qhsJson(after = "zz"))
    }

    @Test
    fun parseAcceptsOptional0xPrefix() {
        val p = QhsProfile.parse(qhsJson(before = "0x02", after = "0Xff"))
        assertEquals(0x02.toByte(), p.edits[0].before)
        assertEquals(0xff.toByte(), p.edits[0].after)
    }

    @Test(expected = PatchException::class)
    fun patchThrowsPatchExceptionOnUnexpectedByte() {
        val stock = byteArrayOf(0x99.toByte())
        val p = QhsProfile.parse(qhsJson(before = "02", after = "03", stockSha = QhsProfile.sha256(stock), patchedSha = QhsProfile.sha256(byteArrayOf(0x03))))
        p.patch(stock)
    }

    @Test(expected = PatchException::class)
    fun patchThrowsPatchExceptionOnPatchedShaMismatch() {
        val stock = byteArrayOf(0x02)
        val p = QhsProfile.parse(qhsJson(before = "02", after = "03", stockSha = QhsProfile.sha256(stock), patchedSha = "deadbeef"))
        p.patch(stock)
    }
}
