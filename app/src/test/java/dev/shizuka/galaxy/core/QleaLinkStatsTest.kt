// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** QLEA lines as dsplog prints them, taken from SM-S931Z + SOUNDPEATS Air6 Pro captures. */
class QleaLinkStatsTest {
    private val p = "2d095:02:  ADSP:[AS]: "
    private val q = "${p}aptX Adaptive 3.0 QLEA: "

    private fun block(s: LinkStats, t: Double, state: String = "HQ5_LOSSLESS", bps: Long = 1_740_000, flushed: Pair<Long, Long> = 0L to 0L, prefix: String = p) {
        val qq = "${prefix}aptX Adaptive 3.0 QLEA: "
        s.feed(t, "${qq}Encoding State- STATE_ENCLEVEL_$state (179 packets)")
        s.feed(t, "${qq}Bit rate- $bps (${bps / 1000} kbps)")
        s.feed(t, "${qq}Payload size- 1632")
        s.feed(t, "${qq}QHS- 5")
        s.feed(t, "${qq}RSSI level- -40.872982")
        s.feed(t, "${qq}Wifi 2.4 GHz active- 0")
        s.feed(t, "${qq}Negotiated sample rate- 48000")
        s.feed(t, "${prefix}ax3ble_QualityLevelCompute: WC LongPER is left 0.131790, LongPER is right 16.079983")
        s.feed(t, "${qq}New Packet Stats for Channel [0] flushed_pkt_cnt=${flushed.first}, unacked_pkt_cnt=${flushed.first}")
        s.feed(t, "${prefix}SPF_AX3_BLE_ENC: stream 0 rssi [ 0 ] is -40, stream 1 rssi [ 1 ] is -43, MIN is -43")
        s.feed(t, "${qq}New Packet Stats for Channel [1] flushed_pkt_cnt=${flushed.second}, unacked_pkt_cnt=${flushed.second}")
    }

    @Test
    fun losslessStateBitrateAndEarbuds() {
        val s = LinkStats()
        for (i in 0 until 20) block(s, 100.0 + i * 0.1)
        assertTrue(s.active())
        assertEquals(1_740_000L, s.bitrateBps())
        val j = s.toJson()
        assertEquals("qlea", j.getString("codec"))
        assertEquals(5, j.getInt("level"))
        assertTrue(j.getBoolean("lossless"))
        assertEquals(-43, j.getInt("rssi_dbm"))
        assertEquals("imcl", j.getString("rssi_source"))
        assertTrue(j.isNull("target_bps"))
        val ql = j.getJSONObject("qlea")
        assertEquals(5, ql.getInt("qhs_level"))
        assertEquals(1632, ql.getInt("payload_bytes"))
        assertEquals(48000, ql.getInt("sample_rate_hz"))
        val ears = ql.getJSONArray("ears")
        assertEquals(-40, ears.getJSONObject(0).getInt("rssi_dbm"))
        assertEquals(16.1, ears.getJSONObject(1).getDouble("retransmit_pct"), 1e-9)
        assertEquals(0.0, ears.getJSONObject(0).getDouble("lost_per_s"), 1e-9)
        assertEquals(0L, ql.getLong("lost_total"))
    }

    @Test
    fun lossRateFromCumulativeCounters() {
        val s = LinkStats()
        // QHS6 hold: about 19 flushed packets a second on each earbud.
        for (i in 0..30) block(s, 200.0 + i * 0.1, "HQ6_LOSSLESS", 2_094_000, (35L + 19 * i / 10) to (37L + 19 * i / 10))
        val ql = s.toJson().getJSONObject("qlea")
        val left = ql.getJSONArray("ears").getJSONObject(0).getDouble("lost_per_s")
        assertTrue("left $left", left in 17.0..21.0)
        // Totals count only what happened while observed, not the counter's starting value.
        assertEquals(57L + 57L, ql.getLong("lost_total"))
        assertEquals(6, s.toJson().getInt("level"))
    }

    @Test
    fun counterRestartIsNotNegative() {
        val s = LinkStats()
        block(s, 10.0, flushed = 100L to 100L)
        block(s, 10.5, flushed = 110L to 100L)
        block(s, 11.0, flushed = 3L to 0L) // a new CIS began from zero
        assertEquals(13L, s.qlea.toJson(11.0).getJSONArray("ears").getJSONObject(0).getLong("lost_total"))
    }

    @Test
    fun newEncoderInstanceResets() {
        val s = LinkStats()
        block(s, 10.0, flushed = 0L to 0L)
        block(s, 10.5, flushed = 5L to 5L)
        assertEquals(10L, s.qlea.lostTotal())
        block(s, 20.0, "HQ3", 1_032_000, 0L to 0L, prefix = "5f0ab:02:  ADSP:[AS]: ")
        assertEquals(0L, s.qlea.lostTotal())
        assertEquals(3, s.toJson().getInt("level"))
        assertFalse(s.toJson().getBoolean("lossless"))
    }

    @Test
    fun staleAfterStreamStops() {
        val s = LinkStats()
        block(s, 10.0)
        assertTrue(s.active(11.0))
        assertFalse(s.active(20.0))
        val j = s.toJson(20.0)
        assertTrue(j.isNull("codec"))
        assertTrue(j.isNull("qlea"))
        assertNull(s.qlea.minRssiDbm(20.0))
    }

    @Test
    fun historyCarriesLossRate() {
        val s = LinkStats()
        for (i in 0..30) {
            val t = 300.0 + i * 0.1
            block(s, t, flushed = (10L * i / 10) to 0L)
            s.sample(t)
        }
        val lost = s.toJson().getJSONObject("history").getJSONArray("lost_per_s")
        assertEquals(31, lost.length())
        assertTrue(lost.getDouble(30) in 9.0..11.0)
    }

    @Test
    fun otherQleaMessagesAreConsumedQuietly() {
        val s = LinkStats()
        s.feed(1.0, "${q}ENTRY ax3ble_Encode function")
        assertFalse(s.active(1.0)) // no state yet
        assertTrue(s.toJson(1.0).isNull("qlea"))
    }
}
