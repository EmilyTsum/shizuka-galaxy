// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val off = profile.features(reply(0, 25, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0xcc, 0x31))
        assertEquals(profile.disabledHex, off.hex)
        val bad = profile.features(reply(0x01))
        assertFalse(bad.valid)
        assertEquals(1, bad.status)
        assertNull(profile.features(reply(0, 26, 0, 1, 0, 1, 2, 3, 4, 5)).hex)
        assertTrue(on.valid)
    }
}
