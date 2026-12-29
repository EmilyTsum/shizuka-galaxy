// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.QleaLatency
import dev.shizuka.galaxy.patch.QleaProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class QleaTag248Test {
    // Live SM-S931Z tuned Tag 248 (84 B, FT=7, NSE=4, Entry 1 QHS6 Max_PDU=856 = 0x0358).
    private val tunedTag248Hex =
        "00000000000000008c020000e401000040010000000000000200010001000c0007070400010080020100" +
            "58030000300300008c020000e401000040010000020002000200010001000c0007070400010080020200"

    @Test
    fun parseGetReplyExtracts84BytePayload() {
        val reply = QleaProfile.decodeHex("0000f854$tunedTag248Hex")
        val payload = QleaFeature.parseTag248GetReply(reply)
        assertNotNull(payload)
        assertEquals(84, payload!!.size)
        assertArrayEquals(QleaProfile.decodeHex(tunedTag248Hex), payload)
    }

    @Test
    fun parseGetReplyRejectsErrorsAndTruncatedPayloads() {
        val ok = QleaProfile.decodeHex("0000f854$tunedTag248Hex")
        assertNull(QleaFeature.parseTag248GetReply(ok.copyOf(10)))
        assertNull(QleaFeature.parseTag248GetReply(ok.copyOf().also { it[0] = 0x12 }))
        assertNull(QleaFeature.parseTag248GetReply(ok.copyOf().also { it[2] = 0xF7.toByte() }))
        assertNull(QleaFeature.parseTag248GetReply(ok.copyOf().also { it[3] = 0x20 }))
    }

    @Test
    fun patchTag248OnlyModifiesFtAndNsePreservingMaxPdu() {
        val orig = QleaProfile.decodeHex(tunedTag248Hex)
        val high = QleaFeature.patchTag248Payload(orig, QleaLatency.HIGH)
        assertEquals(8, high[32].toInt() and 0xff)
        assertEquals(8, high[33].toInt() and 0xff)
        assertEquals(4, high[34].toInt() and 0xff)
        assertEquals(8, high[74].toInt() and 0xff)
        assertEquals(8, high[75].toInt() and 0xff)
        assertEquals(4, high[76].toInt() and 0xff)

        val low = QleaFeature.patchTag248Payload(orig, QleaLatency.LOW)
        assertEquals(84, low.size)
        // Entry 0 FT/FT/NSE
        assertEquals(2, low[32].toInt() and 0xff)
        assertEquals(2, low[33].toInt() and 0xff)
        assertEquals(4, low[34].toInt() and 0xff)
        // Entry 1 FT/FT/NSE
        assertEquals(2, low[74].toInt() and 0xff)
        assertEquals(2, low[75].toInt() and 0xff)
        assertEquals(4, low[76].toInt() and 0xff)
        // Entry 1 QHS6 Max_PDU (offset 42..43 = 0x58, 0x03 = 856) must remain untouched.
        assertEquals(0x58, low[42].toInt() and 0xff)
        assertEquals(0x03, low[43].toInt() and 0xff)
        // Every other byte must match original.
        val changedOffsets = setOf(32, 33, 34, 74, 75, 76)
        for (i in orig.indices) {
            if (i !in changedOffsets) assertEquals("byte $i changed", orig[i], low[i])
        }

        val setCmd = QleaFeature.buildTag248SetCmd(low)
        assertEquals(87, setCmd.size)
        assertEquals(0x01, setCmd[0].toInt() and 0xff)
        assertEquals(0xF8, setCmd[1].toInt() and 0xff)
        assertEquals(0x54, setCmd[2].toInt() and 0xff)
        assertArrayEquals(low, setCmd.copyOfRange(3, setCmd.size))
    }
}
