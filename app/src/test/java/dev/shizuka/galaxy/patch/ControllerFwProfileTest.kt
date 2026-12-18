// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ControllerFwProfileTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val profile = ControllerFwProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/controller-fw.json").readText())

    private fun entry(tag: Int, vararg value: Int): ByteArray {
        val b = ByteBuffer.allocate(12 + value.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(tag.toShort()).putShort(value.size.toShort()).putInt(0).putInt(0)
        value.forEach { b.put(it.toByte()) }
        return b.array()
    }

    private fun nvm(type: Int, vararg entries: ByteArray): ByteArray {
        val body = entries.fold(ByteArray(0)) { a, e -> a + e }
        val n = body.size
        return byteArrayOf(type.toByte(), n.toByte(), (n shr 8).toByte(), (n shr 16).toByte()) + body
    }

    @Test
    fun appendsOnlyTheTagsTheSourceLacks() {
        val stock = nvm(2, entry(6, 1, 2), entry(161, 2), entry(45, 9), entry(45, 8))
        val source = nvm(3, entry(161, 3, 0), entry(162, 1))
        val out = ControllerFwProfile.merge(stock, source)
        assertArrayEquals(nvm(3, entry(161, 3, 0), entry(162, 1), entry(6, 1, 2), entry(45, 9), entry(45, 8)), out)
    }

    @Test
    fun keepsTheTagsWhereAnotherBoardDiffersFromTheReference() {
        // reference board (b39) and another board (b20) differ in tag 35 and in whether tag 40 exists.
        val reference = nvm(2, entry(6, 1), entry(35, 1), entry(161, 2), entry(220, 5))
        val board = nvm(2, entry(6, 1), entry(35, 7), entry(40, 4), entry(161, 2), entry(220, 5))
        val source = nvm(3, entry(35, 2), entry(161, 3), entry(162, 1), entry(220, 6))
        val out = QualcommNvm.mergeBoard(board, reference, source)
        // 35: board's own value; 161/162: QHS from source; 220: same on both boards, so source; 6/40: appended from board.
        assertArrayEquals(nvm(3, entry(35, 7), entry(161, 3), entry(162, 1), entry(220, 6), entry(6, 1), entry(40, 4)), out)
        // The reference board itself gets exactly the plain merge.
        assertArrayEquals(QualcommNvm.merge(reference, source), QualcommNvm.mergeBoard(reference, reference, source))
    }

    /**
     * Needs SHIZUKA_STOCK_NVM (DZIF hmtnv20.b39), SHIZUKA_SOURCE_NVM (Xiaomi 17 hmtnv20.b39) and
     * SHIZUKA_BOARD_NVMS (other DZIF boards, e.g. hmtnv20.b20 and .b3c, separated by ':'); skipped otherwise.
     */
    @Test
    fun otherBoardsKeepTheirOwnCalibration() {
        val stock = System.getenv("SHIZUKA_STOCK_NVM")?.let(::File)
        val source = System.getenv("SHIZUKA_SOURCE_NVM")?.let(::File)
        val boards = System.getenv("SHIZUKA_BOARD_NVMS")?.split(':')?.map(::File).orEmpty()
        assumeTrue("SHIZUKA_STOCK_NVM / SOURCE_NVM / BOARD_NVMS not set", stock?.isFile == true && source?.isFile == true && boards.isNotEmpty())
        val ref = stock!!.readBytes()
        val src = source!!.readBytes()
        val refTags = QualcommNvm.entries(ref).associateBy { it.tag }
        val srcTags = QualcommNvm.entries(src).associateBy { it.tag }
        for (f in boards) {
            val board = f.readBytes()
            val out = QualcommNvm.entries(profile.mergeNvm(board, src, ref)).associateBy { it.tag }
            for ((tag, e) in QualcommNvm.entries(board).associateBy { it.tag }) {
                val differs = !(e.raw contentEquals refTags[tag]?.raw)
                val want = when {
                    tag == QualcommNvm.TAG_QHS_CAP || tag == QualcommNvm.TAG_QHS_ENABLE -> srcTags[tag] ?: e
                    differs || tag !in srcTags -> e
                    else -> srcTags.getValue(tag)
                }
                assertArrayEquals("${f.name} tag $tag", want.raw, out.getValue(tag).raw)
            }
            assertEquals(true, QualcommNvm.entries(profile.mergeNvm(board, src, ref)).any { it.tag == QualcommNvm.TAG_QHS_ENABLE })
        }
        assertEquals(profile.mergedNvmSha256, ControllerFwProfile.sha256(profile.mergeNvm(ref, src, ref)))
    }

    @Test(expected = PatchException::class)
    fun refusesATruncatedNvm() {
        val good = nvm(2, entry(6, 1, 2))
        ControllerFwProfile.merge(good.copyOf(good.size - 1), good)
    }

    @Test(expected = PatchException::class)
    fun refusesUnprofiledFiles() {
        profile.mergeNvm(nvm(2, entry(6, 1)), nvm(2, entry(6, 1)))
    }

    /** Needs SHIZUKA_STOCK_NVM (DZIF hmtnv20.b39) and SHIZUKA_SOURCE_NVM (Xiaomi 14 hmtnv20.b39); skipped otherwise. */
    @Test
    fun mergesTheProfiledFiles() {
        val stock = System.getenv("SHIZUKA_STOCK_NVM")?.let(::File)
        val source = System.getenv("SHIZUKA_SOURCE_NVM")?.let(::File)
        assumeTrue("SHIZUKA_STOCK_NVM / SHIZUKA_SOURCE_NVM not set", stock?.isFile == true && source?.isFile == true)
        val out = profile.mergeNvm(stock!!.readBytes(), source!!.readBytes())
        assertEquals(profile.mergedNvmSha256, ControllerFwProfile.sha256(out))
    }

    private fun reply(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test
    fun matchesPrimaryAndAlternativePairsWithoutMixing() {
        assertEquals(2, profile.sources.size)
        val xm17 = profile.sources[0]
        val xm14 = profile.sources[1]
        assertTrue(xm17.build.contains("2.0.3-00035"))
        assertTrue(xm14.build.contains("2.0.1-00355"))
        assertEquals(xm17, profile.matchSources(xm17.firmwareSha256, xm17.nvmSha256))
        assertEquals(xm14, profile.matchSources(xm14.firmwareSha256, xm14.nvmSha256))
        // Never mix firmware from one release with NVM from another.
        assertNull(profile.matchSources(xm17.firmwareSha256, xm14.nvmSha256))
        assertNull(profile.matchSources(xm14.firmwareSha256, xm17.nvmSha256))
    }

    @Test
    fun readsTheQhsBits() {
        assertTrue(profile.qhsOn(reply(0, 25, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0xfc, 0x31))!!)
        assertFalse(profile.qhsOn(reply(0, 25, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0xcc, 0x31))!!)
        assertFalse(profile.qhsOn(reply(0, 25, 0, 1, 0, 0x1c, 0x7d, 0x7f, 0xdc, 0x31))!!)
        assertNull(profile.qhsOn(reply(0x01)))
    }
}
