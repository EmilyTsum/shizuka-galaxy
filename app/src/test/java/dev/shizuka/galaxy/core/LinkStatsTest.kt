// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lines as dsplog prints them, taken from SM-S931Z captures. */
class LinkStatsTest {
    private val p = "b09d:02:  ADSP:[AS]: "

    private fun dispatch(side: String, n: Int, len: Int) =
        "${p}CAPI V2 APTX ADAPTIVE ENC:PROCESS()- dispatching $side Enc pkt #$n at cycle 0, " +
            "output[port]->buf_ptr[0].data_ptr is B1481430, actual_data_len = $len"

    @Test
    fun r2BitrateFromDispatchedPackets() {
        val s = LinkStats()
        // 31.25 packets a second per side, 968 bytes each: 484 kbit/s.
        for (i in 0 until 64) {
            val t = 100.0 + i * 0.032
            s.feed(t, dispatch("Left", i, 968))
            s.feed(t, dispatch("Right", i, 968))
        }
        s.feed(102.1, "${p}CAPI V2 APTX ADAPTIVE ENC:  PROCESS(): aptXEncode_SetBitRate() set to desired value  460000 kbps, System mode is 3, Latency state is 3 ")
        val bps = s.bitrateBps()!!
        assertTrue("bitrate $bps", bps in 470_000..500_000)
        assertEquals(460_000L, s.targetBps)
        assertTrue(s.active())
    }

    @Test
    fun feedbackLevelAndRssi() {
        val s = LinkStats()
        s.feed(10.0, dispatch("Left", 1, 968))
        s.feed(10.0, "${p}IMCL_PARAM_ID_BT_BIT_RATE_LEVEL_ENCODER_FEEDBACK br_level =  3 ")
        s.feed(10.1, "${p}IMCL_PARAM_ID_BT_SIDEBAND_ENCODER_FEEDBACK - COP_SIDEBAND_ID_ENCODER_FEEDBACK_A2DP_LINK_RSSI RSSI value after applying a smoothing filter is -4.400000, the raw RSSI is -44")
        s.feed(10.2, "${p}IMCL_PARAM_ID_BT_SIDEBAND_ENCODER_FEEDBACK - COP_SIDEBAND_ID_ENCODER_FEEDBACK_WIFI_ACTIVITY Wi-fi 2.4GHz is 0 ")
        assertEquals(3, s.level)
        assertEquals("feedback", s.levelSource)
        assertEquals(-44, s.rssiDbm)
        val json = s.toJson(10.5)
        assertEquals(-44, json.getInt("rssi_dbm"))
        assertFalse(json.getBoolean("wifi_24ghz"))
    }

    @Test
    fun r3SummaryGivesLevelAndFrameBudget() {
        val s = LinkStats()
        val q = "0097:02:  ADSP:[AS]: SPF APTX_ADAPTIVE3_ENC: "
        s.feed(5.0, "$q | Packet- #191 | HQ State- STATE_ENCLEVEL_5_LOSSLESS | Size- 960 | Channels- 2 | Interval- 15.0 | Split-TX- 1")
        s.feed(5.0, "$q | Page Scan- 0 | QHS- 1 | Audio bits/sample - 1 | Detected 16 bit - 0 | Sample rate - 44100")
        // Locked: no feedback received (raw 0), the smoothed value is the hook's.
        s.feed(5.0, "$q | qlevel- 5 | raw rssi- 0 | rssi- -3.50 | BT Links- 1 | BLE Links- 0 | Wifi 2.4 GHz- 0 | BLE Scan- 0")
        assertNull(s.rssiDbm)
        s.feed(5.1, "$q | qlevel- 4 | raw rssi- -47 | rssi- -4.60 | BT Links- 1 | BLE Links- 0 | Wifi 2.4 GHz- 0 | BLE Scan- 0")
        assertEquals(-47, s.rssiDbm)
        s.feedbackCut = true
        assertTrue(s.toJson().isNull("rssi_dbm"))
        assertEquals(5, s.level)
        assertEquals(true, s.lossless)
        assertEquals("encoder", s.levelSource)
        assertEquals(1_024_000L, s.bitrateBps())
        assertEquals(true, s.toJson().get("qhs"))
    }

    @Test
    fun staleValuesAndNewEncoderInstance() {
        val s = LinkStats()
        s.feed(1.0, dispatch("Left", 1, 968))
        s.feed(1.0, "${p}IMCL_PARAM_ID_BT_BIT_RATE_LEVEL_ENCODER_FEEDBACK br_level =  4 ")
        assertFalse(s.active(10.0))
        assertNull(s.bitrateBps(10.0))
        s.sample(10.0)
        assertTrue(s.toJson(10.0).getJSONObject("history").getJSONArray("bitrate_kbps").isNull(0))
        // A new instance (after a stream restart) starts clean.
        s.feed(11.0, "1b0a:02:  ADSP:[AS]: CAPI V2 APTX ADAPTIVE ENC:  PROCESS(): aptXEncode_SetBitRate() set to desired value  340000 kbps, System mode is 3, Latency state is 3 ")
        assertNull(s.level)
        assertEquals(340_000L, s.targetBps)
    }

    @Test
    fun readerLineFormat() {
        val s = LinkStats()
        assertTrue(s.feed("1662.347 ${dispatch("Right", 3618, 968)}"))
        assertFalse(s.feed("garbage"))
    }

    @Test
    fun nonSplitR2ActiveAndBitrateFromSetBitRate() {
        val s = LinkStats()
        // HQ 48 kHz / non-split LL emits SetBitRate, br_level and RSSI without Left/Right dispatch.
        s.feed(20.0, "${p}CAPI V2 APTX ADAPTIVE ENC:  PROCESS(): aptXEncode_SetBitRate() set to desired value  290000 kbps, System mode is 3, Latency state is 3 ")
        s.feed(20.1, "${p}IMCL_PARAM_ID_BT_BIT_RATE_LEVEL_ENCODER_FEEDBACK br_level =  2 ")
        s.feed(20.2, "${p}IMCL_PARAM_ID_BT_SIDEBAND_ENCODER_FEEDBACK - COP_SIDEBAND_ID_ENCODER_FEEDBACK_A2DP_LINK_RSSI RSSI value after applying a smoothing filter is -4.700000, the raw RSSI is -47")
        assertTrue(s.active(21.0))
        assertEquals(290_000L, s.bitrateBps(21.0))
        val json = s.toJson(21.0)
        assertTrue(json.getBoolean("active"))
        assertEquals(290_000L, json.getLong("bitrate_bps"))
        assertEquals(-47, json.getInt("rssi_dbm"))
        assertEquals("feedback", json.getString("rssi_source"))
    }

    @Test
    fun controllerRssiUsedWhenFeedbackCut() {
        val s = LinkStats()
        s.feed(30.0, dispatch("Left", 1, 968))
        s.feed(30.1, "${p}IMCL_PARAM_ID_BT_SIDEBAND_ENCODER_FEEDBACK - COP_SIDEBAND_ID_ENCODER_FEEDBACK_A2DP_LINK_RSSI RSSI value after applying a smoothing filter is -3.500000, the raw RSSI is -35")
        s.feedbackCut = true
        // Without controller RSSI, fixed hook RSSI (-35) stays hidden.
        assertTrue(s.toJson(30.5).isNull("rssi_dbm"))
        // Controller raw RSSI fills in live link RSSI under lock.
        s.feedControllerRssi(30.6, -51)
        val json = s.toJson(31.0)
        assertEquals(-51, json.getInt("rssi_dbm"))
        assertEquals("controller", json.getString("rssi_source"))
        s.sample(31.0)
        assertEquals(-51, s.toJson(31.0).getJSONObject("history").getJSONArray("rssi_dbm").getInt(0))
    }

    @Test
    fun freshnessToleratesMillisecondRoundingWithoutFlapping() {
        assertTrue(isFresh(100.0000, 100.0005))
        assertTrue(isFresh(100.0000, 100.0499))
        assertFalse(isFresh(100.0000, 100.1000))
        assertTrue(isFresh(103.0000, 100.0000))
        assertFalse(isFresh(103.0001, 100.0000))

        val s = LinkStats()
        s.feed(10.0, "${p}IMCL_PARAM_ID_BT_BIT_RATE_LEVEL_ENCODER_FEEDBACK br_level =  5 ")
        assertTrue(s.a2dpLevelFresh(12.0))
        assertFalse(s.a2dpLevelFresh(15.0))
    }
}
