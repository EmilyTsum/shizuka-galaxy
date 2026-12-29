// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class QualcommBtFwTest {
    private fun syntheticTlv(size: Int): ByteArray {
        val buf = ByteArray(size)
        buf[0] = 0x01
        val body = size - 4
        buf[1] = (body and 0xff).toByte()
        buf[2] = ((body ushr 8) and 0xff).toByte()
        buf[3] = ((body ushr 16) and 0xff).toByte()
        val crcOff = size - 36
        buf[4] = (crcOff and 0xff).toByte()
        buf[5] = ((crcOff ushr 8) and 0xff).toByte()
        buf[6] = ((crcOff ushr 16) and 0xff).toByte()
        buf[7] = ((crcOff ushr 24) and 0xff).toByte()
        QualcommBtFw.recomputeIntegrity(buf)
        return buf
    }

    @Test
    fun validatesAndRecomputesIntegrity() {
        val tlv = syntheticTlv(256)
        QualcommBtFw.validateIntegrity(tlv)
        // Unknown/different-size build passes through unchanged.
        assertArrayEquals(tlv, QualcommBtFw.patchIsoWorkStealing(tlv))
    }

    @Test(expected = PatchException::class)
    fun rejectsCorruptCrc() {
        val tlv = syntheticTlv(256)
        tlv[0x40] = (tlv[0x40].toInt() xor 0x01).toByte()
        QualcommBtFw.validateIntegrity(tlv)
    }

    @Test(expected = PatchException::class)
    fun rejectsCorruptShaTrailer() {
        val tlv = syntheticTlv(256)
        tlv[tlv.size - 1] = (tlv[tlv.size - 1].toInt() xor 0x80).toByte()
        QualcommBtFw.validateIntegrity(tlv)
    }

    @Test(expected = PatchException::class)
    fun rejectsTruncatedTlv() {
        val tlv = syntheticTlv(256)
        QualcommBtFw.patchIsoWorkStealing(tlv.copyOf(tlv.size - 1))
    }

    @Test
    fun leavesUnknownSameSizeBuildUntouched() {
        val tlv = syntheticTlv(280_368)
        val out = QualcommBtFw.patchIsoWorkStealing(tlv)
        assertArrayEquals(tlv, out)
    }

    /**
     * Optional real-binary check: set SHIZUKA_SOURCE_FW to Xiaomi 17's Hamilton 2.0.3-00035
     * `hmtbtfw20.tlv` (`003c5458...`) to verify exact patched output and idempotency.
     */
    @Test
    fun patchesHamilton203WorkStealingAndIsIdempotent() {
        val fwFile = System.getenv("SHIZUKA_SOURCE_FW")?.let(::File)
        assumeTrue("SHIZUKA_SOURCE_FW not set", fwFile?.isFile == true)
        val stock = fwFile!!.readBytes()
        assertEquals(
            "003c54582f92a041f8ee81b9de5ad7dda4cde55be9060c3915021ca884b8175a",
            ControllerFwProfile.sha256(stock),
        )
        val patched = QualcommBtFw.patchIsoWorkStealing(stock)
        assertFalse(stock.contentEquals(patched))
        assertEquals(stock.size, patched.size)
        QualcommBtFw.validateIntegrity(patched)
        assertEquals(
            "33b930c45880352a7e714fc207c1e9ab733f1cbf755c16c63ec7ce8336496105",
            ControllerFwProfile.sha256(patched),
        )
        // Idempotent when called a second time on already-patched firmware.
        assertArrayEquals(patched, QualcommBtFw.patchIsoWorkStealing(patched))
    }
}
