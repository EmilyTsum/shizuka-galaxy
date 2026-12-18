// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Runs the patcher on the real SM-S931Z DZIF libar-gsl.so. Vendor binaries are
 * not in the repository, so set SHIZUKA_STOCK_GSL to a local copy; the test is
 * skipped otherwise. Needs tools/build-native.sh to have run first.
 */
class GslPatcherTest {
    private lateinit var stock: ByteArray
    private lateinit var payload: ByteArray
    private lateinit var root: File
    private val profile = GslProfile(
        stockSha256 = "4d7219f3d1e167c29548aebac62d827c17ef88e5f46be4831d9dd1c003caf6bc",
        spfFillReturnRva = 0x24e20,
        encoderSg = 0xb00000abL,
        graphPortOffset = 0xa4,
    )

    @Before
    fun load() {
        root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
        val stockFile = System.getenv("SHIZUKA_STOCK_GSL")?.let(::File)
        val payloadFile = File(root, "build/native/qlock.elf")
        assumeTrue("SHIZUKA_STOCK_GSL not set", stockFile?.isFile == true)
        assumeTrue("run tools/build-native.sh first", payloadFile.isFile)
        stock = stockFile!!.readBytes()
        payload = payloadFile.readBytes()
    }

    @Test
    fun patchesFourPltEntriesAndFillsProfile() {
        val result = GslPatcher.patch(stock, payload, profile)
        val r = result.report
        assertEquals(
            mapOf(
                "acdb_ioctl" to 0x38d5cL,
                "__gpr_cmd_async_send" to 0x38d00L + 32 + 83 * 24 + 12,
                "gsl_signal_set" to 0x38d00L + 32 + 79 * 24 + 12,
                "gsl_send_spf_cmd_wait_for_basic_rsp" to 0x38d00L + 32 + 85 * 24 + 12,
            ),
            r.edits.associate { it.name to it.rva },
        )
        assertEquals(0L, r.payloadDelta) // stock ends below 0x44000, payload linked at 0x48000
        assertEquals(0x3c570L, r.gotAllocRva)
        assertEquals(0x3c568L, r.gotFreeRva)

        val out = Elf64(result.bytes)
        assertEquals(Elf64(stock).phnum + 3, out.phnum)
        val b = ByteBuffer.wrap(result.bytes).order(ByteOrder.LITTLE_ENDIAN)
        val off = out.fileOffset(r.profileRva, 32)
        assertEquals(r.profileRva.toInt(), b.getInt(off + 12))
        assertEquals(0x24e20, b.getInt(off + 16))
        assertEquals(0x3c570, b.getInt(off + 20))
        assertEquals(0x3c568, b.getInt(off + 24))
        assertEquals(0xb00000ab.toInt(), b.getInt(off + 28))
        assertEquals(0xa4, b.getInt(off + 32))
        assertEquals("SHZQL01", String(result.bytes, out.fileOffset(r.stateRva, 8), 7, Charsets.US_ASCII))

        // Deterministic, so a verified-hash list can describe the result.
        assertArrayEquals(result.bytes, GslPatcher.patch(stock, payload, profile).bytes)

        File(root, "build/native/patched-libar-gsl.so").writeBytes(result.bytes)
    }

    @Test
    fun analyzesStockGslDynamically() {
        val analyzed = GslAnalyzer.analyze(stock)
        assertEquals(profile.stockSha256, analyzed.stockSha256)
        assertEquals(profile.spfFillReturnRva, analyzed.spfFillReturnRva)
        assertEquals(profile.encoderSg, analyzed.encoderSg)
        assertEquals(profile.graphPortOffset, analyzed.graphPortOffset)
        assertEquals(28, analyzed.graphRegister)
        // Patching with the dynamically analyzed profile is byte-identical to the verified build.
        assertArrayEquals(GslPatcher.patch(stock, payload, profile).bytes, GslPatcher.patch(stock, payload, analyzed).bytes)
    }

    @Test
    fun rejectsOtherBuilds() {
        val other = stock.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertNotNull(runCatching { GslPatcher.patch(other, payload, profile) }.exceptionOrNull() as? PatchException)
    }

    @Test
    fun rejectsWrongCallSite() {
        val bad = profile.copy(spfFillReturnRva = 0x24e24)
        assertNotNull(runCatching { GslPatcher.patch(stock, payload, bad) }.exceptionOrNull() as? PatchException)
    }
}
