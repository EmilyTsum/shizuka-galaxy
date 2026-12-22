// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import dev.shizuka.galaxy.ui.A2dpCodecs.ADAPTIVE
import dev.shizuka.galaxy.ui.A2dpCodecs.HQ
import dev.shizuka.galaxy.ui.A2dpCodecs.LL
import dev.shizuka.galaxy.ui.A2dpCodecs.LOSSLESS
import dev.shizuka.galaxy.ui.A2dpCodecs.Setting
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class A2dpCodecsTest {
    /** What the Air6 Pro reported over A2DP on the SM-S931Z (both families share the capability bits). */
    private val dev = JSONObject(
        """{"codec_type":7,"codec_specific1":4096,"sample_rate_hz":96000,"bits_per_sample":24,"choices":[
            {"family":"adaptive","sample_rates_hz":[44100,48000,96000],"bits_per_sample":[24,16]},
            {"family":"lossless","sample_rates_hz":[44100,48000,96000],"bits_per_sample":[16,24]}]}""",
    )
    private val offered = A2dpCodecs.offered(dev)

    @Test fun offersAdaptiveRatesAndLosslessAtCdQualityOnly() {
        assertEquals(listOf(96000, 48000, 44100), offered.getValue(ADAPTIVE).rates)
        assertEquals(listOf(24, 16), offered.getValue(ADAPTIVE).bits)
        assertEquals(listOf(44100), offered.getValue(LOSSLESS).rates)
        assertEquals(listOf(16), offered.getValue(LOSSLESS).bits)
    }

    @Test fun readsTheActiveCodec() {
        assertEquals(Setting(ADAPTIVE, HQ, 96000, 24), A2dpCodecs.current(dev))
        assertEquals(LL, A2dpCodecs.current(JSONObject(dev.toString()).put("codec_specific1", 8192))!!.mode)
        assertEquals(LOSSLESS, A2dpCodecs.current(JSONObject(dev.toString()).put("codec_type", 12))!!.family)
        assertNull(A2dpCodecs.current(JSONObject(dev.toString()).put("codec_type", 1)))
    }

    @Test fun changingTheModeKeepsRateAndDepth() {
        val from = Setting(ADAPTIVE, HQ, 96000, 24)
        assertEquals(Setting(ADAPTIVE, LL, 96000, 24), A2dpCodecs.change(offered, from, mode = LL))
        assertEquals(Setting(ADAPTIVE, HQ, 96000, 24), A2dpCodecs.change(offered, from, mode = LL, allowLl = false))
        // Fold8 limits Adaptive LL to 48 kHz / 24 bit (96 kHz LL is not a valid switch).
        assertEquals(Setting(ADAPTIVE, LL, 48000, 24), A2dpCodecs.change(offered, from, mode = LL, llMaxRateHz = 48000))
        assertEquals(Setting(ADAPTIVE, HQ, 96000, 24), A2dpCodecs.change(offered, from, mode = HQ, llMaxRateHz = 48000))
        // Returning from LL to HQ picks the highest offered rate/depth again.
        val fromLl48 = Setting(ADAPTIVE, LL, 48000, 24)
        assertEquals(Setting(ADAPTIVE, HQ, 96000, 24), A2dpCodecs.change(offered, fromLl48, mode = HQ, llMaxRateHz = 48000))
        // An old LL preference must remain recoverable by explicitly choosing HQ.
        val oldLl = Setting(ADAPTIVE, LL, 96000, 24)
        assertEquals(Setting(ADAPTIVE, HQ, 96000, 24), A2dpCodecs.change(offered, oldLl, mode = HQ, allowLl = false))
        assertEquals(Setting(ADAPTIVE, HQ, 96000, 24), A2dpCodecs.change(offered, oldLl, allowLl = false))
    }

    @Test fun losslessForcesItsOnlyFormat() {
        val from = Setting(ADAPTIVE, LL, 96000, 24)
        assertEquals(Setting(LOSSLESS, HQ, 44100, 16), A2dpCodecs.change(offered, from, family = LOSSLESS))
    }

    @Test fun backToAdaptiveFromLosslessKeepsTheRateAndTakesTheHighestDepth() {
        val from = Setting(LOSSLESS, HQ, 44100, 16)
        assertEquals(Setting(ADAPTIVE, HQ, 44100, 24), A2dpCodecs.change(offered, from, family = ADAPTIVE))
    }

    @Test fun aDepthPickedWithinTheSameCodecIsKept() {
        val from = Setting(ADAPTIVE, HQ, 96000, 16)
        assertEquals(Setting(ADAPTIVE, HQ, 48000, 16), A2dpCodecs.change(offered, from, rate = 48000))
    }

    @Test fun aRateTheCodecLacksBecomesTheNearestHigherOnATie() {
        val caps = mapOf(ADAPTIVE to A2dpCodecs.Caps(listOf(96000, 44100), listOf(24)))
        assertEquals(44100, A2dpCodecs.change(caps, Setting(ADAPTIVE, HQ, 48000, 24))!!.rate)
        val tie = mapOf(ADAPTIVE to A2dpCodecs.Caps(listOf(50000, 46000), listOf(24)))
        assertEquals(50000, A2dpCodecs.change(tie, Setting(ADAPTIVE, HQ, 48000, 24))!!.rate)
    }

    @Test fun fromAnotherCodecStartsAtAdaptiveHqHighest() {
        assertEquals(Setting(ADAPTIVE, HQ, 96000, 24), A2dpCodecs.change(offered, null, family = ADAPTIVE))
    }

    @Test fun aCodecTheEarbudsLackIsNoChange() {
        assertNull(A2dpCodecs.change(mapOf(ADAPTIVE to offered.getValue(ADAPTIVE)), null, family = LOSSLESS))
    }
}
