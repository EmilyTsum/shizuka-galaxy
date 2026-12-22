// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Patches the real DZIF libbluetooth_jni.so / libsehbluetooth_audio_session_aidl.so
 * and expects exactly the libraries that were tested on the device. Needs
 * tools/build-aptx.sh to have run and SHIZUKA_STOCK_DIR pointing at the
 * stock files; skipped otherwise.
 */
class AppendPatcherTest {
    private lateinit var native: File
    private lateinit var stockDir: File
    private lateinit var profile: AptxProfile

    @Before
    fun load() {
        val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
        native = File(root, "build/native")
        assumeTrue("run tools/build-aptx.sh first", File(native, "aptx.json").isFile)
        profile = AptxProfile.parse(File(native, "aptx.json").readText())
        val dir = System.getenv("SHIZUKA_STOCK_DIR")?.let(::File)
        assumeTrue("SHIZUKA_STOCK_DIR not set", dir?.isDirectory == true)
        stockDir = dir!!
    }

    private fun stock(t: AppendTarget) = File(stockDir, t.path.substringAfterLast('/')).readBytes()

    @Test
    fun reproducesTestedLibraries() {
        for (t in profile.targets) {
            val r = AppendPatcher.patch(stock(t), File(native, t.payload).readBytes(), t, profile.metadataVa)
            if (t.testedPatchedSha256 != null) {
                assertEquals(t.key, t.testedPatchedSha256, r.sha256)
                assertTrue(r.tested)
            } else {
                // Experimental device profiles (e.g. Fold8) have no device-tested hash yet.
                assertFalse(r.tested)
                assertTrue(r.sha256.isNotEmpty())
            }
        }
    }

    @Test
    fun refusesChangedStockBytes() {
        val t = profile.targets.first { it.key == "hal" }
        val edit = t.edits.first()
        val bad = t.copy(edits = listOf(ByteEdit(edit.what, edit.vaddr, edit.after, edit.before)) + t.edits.drop(1))
        try {
            AppendPatcher.patch(stock(t), File(native, t.payload).readBytes(), bad, profile.metadataVa)
            fail("accepted wrong stock bytes")
        } catch (e: PatchException) {
            assertTrue(e.message!!, e.message!!.contains("differ from the profile"))
        }
    }

    @Test
    fun appendTokenKeepsExistingList() {
        val p = ManagedProperty.AppendToken("x", "aptx_hd", "-")
        assertEquals("sbc-aptx-ssc-hifi-aptx_hd", p.wanted("sbc-aptx-ssc-hifi"))
        assertEquals("sbc-aptx-ssc-hifi-aptx_hd", p.wanted("sbc-aptx-ssc-hifi-aptx_hd"))
        assertEquals("aptx_hd", p.wanted(""))
    }
}
