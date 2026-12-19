// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class QualcommNvmTuneTest {
    private fun entry(tag: Int, value: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(12 + value.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(tag.toShort()).putShort(value.size.toShort()).putInt(0).putInt(0)
        b.put(value)
        return b.array()
    }

    private fun nvm(type: Int, vararg entries: ByteArray): ByteArray {
        val body = entries.fold(ByteArray(0)) { a, e -> a + e }
        val n = body.size
        return byteArrayOf(type.toByte(), n.toByte(), (n shr 8).toByte(), (n shr 16).toByte()) + body
    }

    private fun putU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xff).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xff).toByte()
    }

    private fun getU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xff) or ((buf[offset + 1].toInt() and 0xff) shl 8)

    private fun putU32Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xff).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xff).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xff).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun getU32Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xff) or
            ((buf[offset + 1].toInt() and 0xff) shl 8) or
            ((buf[offset + 2].toInt() and 0xff) shl 16) or
            ((buf[offset + 3].toInt() and 0xff) shl 24)

    @Test
    fun patchesTag248FtAndTags161And162PerThresholds() {
        val tag248 = ByteArray(84) { 0x11.toByte() }.apply {
            this[0x1f] = 0x05 // sentinel adjacent to Entry 0: must stay untouched
            this[0x20] = 0x05 // Entry 0 max_ft
            this[0x21] = 0x05 // Entry 0 nominal_ft
            this[0x22] = 0x05 // sentinel adjacent to Entry 0: must stay untouched
            putU32Le(this, 0x2a, 982) // Entry 1 Max_PDU(QHS6): 982 (0x03d6) -> 856 (0x0358)
            this[0x49] = 0x05 // sentinel adjacent to Entry 1: must stay untouched
            this[0x4a] = 0x05 // Entry 1 max_ft
            this[0x4b] = 0x05 // Entry 1 nominal_ft
            this[0x4c] = 0x05 // sentinel adjacent to Entry 1: must stay untouched
        }
        val tag161 = ByteArray(0x80) { 0x22.toByte() }.apply {
            putU16Le(this, 0x10, 1670) // unrelated offset: must stay untouched
            putU16Le(this, 0x6c, 1670) // QHS6 PER step-down threshold
        }
        val tag162 = ByteArray(0x60) { 0x33.toByte() }.apply {
            putU16Le(this, 0x10, 1670) // unrelated offset: must stay untouched
            putU16Le(this, 0x44, 1670) // QHS6 PER step-down threshold
        }
        val otherTag = ByteArray(0x80) { 0x05.toByte() }.apply {
            putU16Le(this, 0x6c, 1670)
            putU16Le(this, 0x44, 1670)
        }

        val input = nvm(
            2,
            entry(QualcommNvm.TAG_QHS_CAP, tag161),
            entry(QualcommNvm.TAG_QHS_ENABLE, tag162),
            entry(QualcommNvm.TAG_ISO_QHS_FT, tag248),
            entry(99, otherTag),
        )
        val snapshot = input.copyOf()

        val out = QualcommNvm.tuneQhsIso(input)

        // Pure and length-preserving.
        assertArrayEquals(snapshot, input)
        assertEquals(input.size, out.size)

        val expected248 = tag248.copyOf().apply {
            this[0x20] = 0x07
            this[0x21] = 0x07
            putU32Le(this, 0x2a, 856)
            this[0x4a] = 0x07
            this[0x4b] = 0x07
        }
        val expected161 = tag161.copyOf().apply {
            putU16Le(this, 0x6c, 2500)
        }
        val expected162 = tag162.copyOf().apply {
            putU16Le(this, 0x44, 2500)
        }
        val expected = nvm(
            2,
            entry(QualcommNvm.TAG_QHS_CAP, expected161),
            entry(QualcommNvm.TAG_QHS_ENABLE, expected162),
            entry(QualcommNvm.TAG_ISO_QHS_FT, expected248),
            entry(99, otherTag),
        )
        assertArrayEquals(expected, out)

        // Verify exact LE byte encoding for Tag 248 Max_PDU(QHS6) 856 (0x0358 -> 0x58, 0x03, 0x00, 0x00)
        // and Tags 161/162 PER threshold 2500 (0x09C4 -> 0xC4, 0x09).
        val parsed = QualcommNvm.entries(out).associateBy { it.tag }
        val e248 = parsed.getValue(QualcommNvm.TAG_ISO_QHS_FT)
        assertEquals(0x58.toByte(), out[e248.valueOffset + 0x2a])
        assertEquals(0x03.toByte(), out[e248.valueOffset + 0x2b])
        assertEquals(0x00.toByte(), out[e248.valueOffset + 0x2c])
        assertEquals(0x00.toByte(), out[e248.valueOffset + 0x2d])
        assertEquals(856, getU32Le(out, e248.valueOffset + 0x2a))

        val e161 = parsed.getValue(QualcommNvm.TAG_QHS_CAP)
        assertEquals(0xC4.toByte(), out[e161.valueOffset + 0x6c])
        assertEquals(0x09.toByte(), out[e161.valueOffset + 0x6d])
        assertEquals(2500, getU16Le(out, e161.valueOffset + 0x6c))

        val e162 = parsed.getValue(QualcommNvm.TAG_QHS_ENABLE)
        assertEquals(0xC4.toByte(), out[e162.valueOffset + 0x44])
        assertEquals(0x09.toByte(), out[e162.valueOffset + 0x45])
        assertEquals(2500, getU16Le(out, e162.valueOffset + 0x44))

        // Idempotent: second application produces identical bytes (Max_PDU stays 856).
        val second = QualcommNvm.tuneQhsIso(out)
        assertArrayEquals(out, second)
        assertEquals(856, getU32Le(second, e248.valueOffset + 0x2a))
    }

    @Test
    fun patchesAtExactMinimumTagLengths() {
        val tag248 = ByteArray(0x4c).apply {
            this[0x20] = 0x05
            this[0x21] = 0x05
            putU32Le(this, 0x2a, 982)
            this[0x4a] = 0x05
            this[0x4b] = 0x05
        }
        val tag161 = ByteArray(0x6e).apply { putU16Le(this, 0x6c, 1670) }
        val tag162 = ByteArray(0x46).apply { putU16Le(this, 0x44, 1670) }

        val input = nvm(
            2,
            entry(QualcommNvm.TAG_ISO_QHS_FT, tag248),
            entry(QualcommNvm.TAG_QHS_CAP, tag161),
            entry(QualcommNvm.TAG_QHS_ENABLE, tag162),
        )
        val out = QualcommNvm.tuneQhsIso(input)
        val parsed = QualcommNvm.entries(out).associateBy { it.tag }

        val e248 = parsed.getValue(QualcommNvm.TAG_ISO_QHS_FT)
        assertEquals(0x07.toByte(), out[e248.valueOffset + 0x20])
        assertEquals(0x07.toByte(), out[e248.valueOffset + 0x21])
        assertEquals(856, getU32Le(out, e248.valueOffset + 0x2a))
        assertEquals(0x07.toByte(), out[e248.valueOffset + 0x4a])
        assertEquals(0x07.toByte(), out[e248.valueOffset + 0x4b])
        assertEquals(2500, getU16Le(out, parsed.getValue(QualcommNvm.TAG_QHS_CAP).valueOffset + 0x6c))
        assertEquals(2500, getU16Le(out, parsed.getValue(QualcommNvm.TAG_QHS_ENABLE).valueOffset + 0x44))
    }

    @Test
    fun leavesNonMatchingValuesUntouched() {
        val tag248 = ByteArray(84).apply {
            this[0x20] = 0x04 // not 0x05
            this[0x21] = 0x06 // not 0x05
            putU32Le(this, 0x2a, 980) // not 982
            this[0x4a] = 0x03 // not 0x05
            this[0x4b] = 0x07 // already 0x07
        }
        val tag161 = ByteArray(0x70).apply { putU16Le(this, 0x6c, 1669) }
        val tag162 = ByteArray(0x50).apply { putU16Le(this, 0x44, 2000) }

        val input = nvm(
            2,
            entry(QualcommNvm.TAG_ISO_QHS_FT, tag248),
            entry(QualcommNvm.TAG_QHS_CAP, tag161),
            entry(QualcommNvm.TAG_QHS_ENABLE, tag162),
        )
        assertArrayEquals(input, QualcommNvm.tuneQhsIso(input))
    }

    @Test
    fun leavesShortTagsUntouchedWithoutThrowing() {
        val short248 = ByteArray(0x4b).apply {
            this[0x20] = 0x05
            this[0x21] = 0x05
            putU32Le(this, 0x2a, 982)
            this[0x4a] = 0x05
        }
        val short161 = ByteArray(0x6d).apply { this[0x6c] = 0x86.toByte() }
        val short162 = ByteArray(0x45).apply { this[0x44] = 0x86.toByte() }

        val input = nvm(
            2,
            entry(QualcommNvm.TAG_ISO_QHS_FT, short248),
            entry(QualcommNvm.TAG_QHS_CAP, short161),
            entry(QualcommNvm.TAG_QHS_ENABLE, short162),
        )
        assertArrayEquals(input, QualcommNvm.tuneQhsIso(input))
    }

    @Test(expected = PatchException::class)
    fun refusesMalformedNvm() {
        val good = nvm(2, entry(QualcommNvm.TAG_ISO_QHS_FT, ByteArray(84)))
        QualcommNvm.tuneQhsIso(good.copyOf(good.size - 1))
    }
}
