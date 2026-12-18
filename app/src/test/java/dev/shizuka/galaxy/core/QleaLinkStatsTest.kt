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
        s.feed(t, "${qq}Profile- ${if (state.contains("LOSSLESS")) "APTX3_PROFILE_LOSSLESS_24BIT" else "APTX3_PROFILE_HIGH_QUALITY"}")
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
        assertEquals(1_740_000L, j.getLong("target_bps"))
        val ql = j.getJSONObject("qlea")
        assertEquals("APTX3_PROFILE_LOSSLESS_24BIT", ql.getString("profile"))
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

    @Test
    fun measuredAndEffectiveBitrateFromTxSummary() {
        val s = LinkStats()
        // 15 ms frames @ 1632 B/ch * 2 ch = 3264 B/frame; 10 frames = 32640 B per 0.15 s -> 1,740,800 bps.
        for (i in 0..10) {
            val t = 400.0 + i * 0.15
            block(s, t, "HQ5_LOSSLESS", 1_740_000L, 0L to 0L)
            s.feed(t, "${q}BN- 2")
            s.feed(t, "SHZ_QLEA_TX bytes=32640 frames=10")
        }
        val cleanBps = s.bitrateBps(401.5)!!
        assertTrue("clean $cleanBps", cleanBps in 1_700_000L..1_780_000L)
        assertEquals(1_740_000L, s.toJson(401.5).getLong("target_bps"))

        // With ~26.7 flushed PDUs/s out of 266.7 PDUs/s (10% loss), effective bitrate drops by ~10%.
        val s2 = LinkStats()
        for (i in 0..20) {
            val t = 500.0 + i * 0.15
            val lostPerEar = (2L * i) // 2 PDUs per 0.15s = 13.33/s per ear -> 26.67/s total
            block(s2, t, "HQ5_LOSSLESS", 1_740_000L, lostPerEar to lostPerEar)
            s2.feed(t, "${q}BN- 2")
            s2.feed(t, "SHZ_QLEA_TX bytes=32640 frames=10")
        }
        val degradedBps = s2.bitrateBps(503.0)!!
        assertTrue("degraded $degradedBps", degradedBps in 1_500_000L..1_620_000L)
    }

    @Test
    fun hq5At96kIsNotLossless() {
        val s = LinkStats()
        s.feed(10.0, "${q}Encoding State- STATE_ENCLEVEL_HQ5_LOSSLESS (179 packets)")
        s.feed(10.0, "${q}Negotiated sample rate- 96000")
        val j = s.toJson(10.0)
        assertEquals(5, j.getInt("level"))
        assertFalse(j.getBoolean("lossless"))
        assertEquals(96000, j.getJSONObject("qlea").getInt("sample_rate_hz"))
    }

    @Test
    fun unackedPacketStatsRateTotalRolloverAndBn() {
        val s = LinkStats()
        for (i in 0..20) {
            val t = 600.0 + i * 0.1
            s.feed(t, "${q}Encoding State- STATE_ENCLEVEL_HQ6_LOSSLESS (179 packets)")
            s.feed(t, "${q}BN- 2")
            s.feed(t, "${q}New Packet Stats for Channel [0] flushed_pkt_cnt=${10L + i}, unacked_pkt_cnt=${50L + 3L * i}")
            s.feed(t, "${q}New Packet Stats for Channel [1] flushed_pkt_cnt=${20L + i / 2}, unacked_pkt_cnt=${40L + i}")
        }
        val ql = s.toJson(602.0).getJSONObject("qlea")
        assertEquals(2, ql.getInt("bn"))
        assertEquals(20L + 10L, ql.getLong("lost_total"))
        assertEquals(60L + 20L, ql.getLong("unacked_total"))
        val ears = ql.getJSONArray("ears")
        assertEquals(60L, ears.getJSONObject(0).getLong("unacked_total"))
        assertEquals(20L, ears.getJSONObject(1).getLong("unacked_total"))
        assertEquals(30.0, ears.getJSONObject(0).getDouble("unacked_per_s"), 0.05)
        assertEquals(10.0, ears.getJSONObject(1).getDouble("unacked_per_s"), 0.05)

        // CIS rollover resets the controller counter to a smaller value without going negative.
        s.feed(602.1, "${q}New Packet Stats for Channel [0] flushed_pkt_cnt=2, unacked_pkt_cnt=4")
        assertEquals(64L, s.qlea.toJson(602.1).getJSONArray("ears").getJSONObject(0).getLong("unacked_total"))
        assertEquals(84L, s.qlea.toJson(602.1).getLong("unacked_total"))

        // New encoder context resets unacked totals and bn.
        val otherQ = "7a1bc:02:  ADSP:[AS]: aptX Adaptive 3.0 QLEA: "
        s.feed(603.0, "${otherQ}Encoding State- STATE_ENCLEVEL_HQ5_LOSSLESS (1 packets)")
        val resetQl = s.qlea.toJson(603.0)
        assertEquals(0L, resetQl.getLong("unacked_total"))
        assertTrue(resetQl.isNull("bn"))
    }

    @Test
    fun packetStatsWithoutUnackedRemainsBackwardsCompatible() {
        val s = LinkStats()
        for (i in 0..20) {
            val t = 700.0 + i * 0.1
            s.feed(t, "${q}Encoding State- STATE_ENCLEVEL_HQ5_LOSSLESS (179 packets)")
            s.feed(t, "${q}New Packet Stats for Channel [0] flushed_pkt_cnt=${100L + 2L * i}")
            s.feed(t, "${q}New Packet Stats for Channel [1] flushed_pkt_cnt=${50L + i}")
        }
        val ql = s.toJson(702.0).getJSONObject("qlea")
        assertTrue(ql.isNull("bn"))
        assertEquals(40L + 20L, ql.getLong("lost_total"))
        assertEquals(0L, ql.getLong("unacked_total"))
        val ears = ql.getJSONArray("ears")
        assertEquals(20.0, ears.getJSONObject(0).getDouble("lost_per_s"), 0.1)
        assertEquals(40L, ears.getJSONObject(0).getLong("lost_total"))
        assertTrue(ears.getJSONObject(0).isNull("unacked_per_s"))
        assertEquals(0L, ears.getJSONObject(0).getLong("unacked_total"))
        assertTrue(ears.getJSONObject(1).isNull("unacked_per_s"))
        assertEquals(0L, ears.getJSONObject(1).getLong("unacked_total"))
    }

    @Test
    fun txGapResetPreventsBitrateDipAndStaleGapClearsRollingWindows() {
        val s = LinkStats()
        // Steady 1.74 Mbps stream: 15 ms frames @ 1632 B/ch * 2 ch = 3264 B/frame; 10 frames / 0.15 s.
        for (i in 0..6) {
            val t = 800.0 + i * 0.15
            block(s, t, "HQ5_LOSSLESS", 1_740_000L, (i.toLong()) to 0L)
            s.feed(t, "${q}BN- 2")
            s.feed(t, "SHZ_QLEA_TX bytes=32640 frames=10")
        }
        // Simulate a 0.8 s dsplog rollover gap (> 0.5 s), then resume steady TX chunks.
        for (i in 0..4) {
            val t = 801.7 + i * 0.15
            block(s, t, "HQ5_LOSSLESS", 1_740_000L, (7L + i) to 0L)
            s.feed(t, "${q}BN- 2")
            s.feed(t, "SHZ_QLEA_TX bytes=32640 frames=10")
        }
        val postGapBps = s.bitrateBps(801.7 + 4 * 0.15)!!
        assertTrue("post-gap bitrate $postGapBps should stay near 1.74 Mbps", postGapBps in 1_650_000L..1_800_000L)

        // Simulate a > 5.0 s pause under the same ADSP context: rolling rate windows clear, totals persist.
        val totalBeforePause = s.qlea.lostTotal()
        val unackedBeforePause = s.qlea.unackedTotal()
        assertTrue(totalBeforePause > 0L)
        assertTrue(unackedBeforePause > 0L)
        block(s, 809.0, "HQ5_LOSSLESS", 1_740_000L, 11L to 0L)
        val resumeQl = s.qlea.toJson(809.0)
        assertEquals(totalBeforePause, resumeQl.getLong("lost_total"))
        assertEquals(unackedBeforePause, resumeQl.getLong("unacked_total"))
        assertTrue(resumeQl.getJSONArray("ears").getJSONObject(0).isNull("lost_per_s"))
        assertTrue(resumeQl.getJSONArray("ears").getJSONObject(0).isNull("unacked_per_s"))

        // After >= 0.5 s of new samples, fresh rates are computed cleanly.
        for (i in 1..6) {
            block(s, 809.0 + i * 0.1, "HQ5_LOSSLESS", 1_740_000L, (11L + i) to 0L)
        }
        val freshEar0 = s.qlea.toJson(809.6).getJSONArray("ears").getJSONObject(0)
        assertEquals(10.0, freshEar0.getDouble("lost_per_s"), 0.2)
        assertEquals(10.0, freshEar0.getDouble("unacked_per_s"), 0.2)
    }
}
