// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecSwitchTest {
    private val profile = DeviceProfile("test", "vendor.audio-hal-aidl", adaptiveType = 7, losslessType = 12, adaptiveHq = 4096L, initRateCodes = emptyMap())
    private val hq96 = CodecSwitch.Target("adaptive", "hq", 96000, 24)
    private fun codec(type: Int, rate: Int, bits: Int, s1: Long) = ActiveCodec("AA:BB:CC:DD:EE:FF", null, type, rate, bits, s1)

    @Test
    fun oneSwitchAtATime() {
        val s = CodecSwitch(profile)
        assertNull(s.busy(0))
        s.requested(hq96, now = 1_000, wallMs = 5)
        assertNotNull(s.busy(2_000))
        // Still the old codec: keeps waiting.
        assertNull(s.observe(codec(12, 44100, 16, 0), 3_000))
        assertEquals(CodecSwitch.State.DONE, s.observe(codec(7, 96000, 24, 4096), 4_000))
        // The stream gets time to come back before the next switch.
        assertNotNull(s.busy(4_000 + CodecSwitch.SETTLE_MS - 1))
        assertNull(s.busy(4_000 + CodecSwitch.SETTLE_MS))
        assertEquals("done", s.toJson()!!.getString("state"))
    }

    @Test
    fun timesOutWhenAndroidDoesNotApplyIt() {
        val s = CodecSwitch(profile)
        s.requested(CodecSwitch.Target("adaptive", "ll", 48000, 24), 0, 0)
        // HQ at the right rate is not LL.
        assertNull(s.observe(codec(7, 48000, 24, 4096), 1_000))
        assertEquals(CodecSwitch.State.FAILED, s.observe(codec(7, 48000, 24, 4096), CodecSwitch.TIMEOUT_MS))
        assertNull(s.observe(codec(7, 48000, 24, 8192), CodecSwitch.TIMEOUT_MS + 1))
    }

    @Test
    fun autoLosslessTargetPicks44k16WhenOffered() {
        val choice = CodecChoice("lossless", listOf(44100), listOf(16))
        val adaptive = ActiveCodec("AA:BB:CC:DD:EE:FF", null, 7, 96000, 24, 4096L, listOf(choice))
        assertEquals(
            CodecSwitch.Target("lossless", "hq", 44100, 16),
            CodecSwitch.autoLosslessTarget(adaptive, losslessType = 12),
        )
        // Already Lossless or the earbud does not offer it: nothing to do.
        assertNull(CodecSwitch.autoLosslessTarget(adaptive.copy(type = 12), losslessType = 12))
        assertNull(CodecSwitch.autoLosslessTarget(adaptive.copy(choices = emptyList()), losslessType = 12))
    }

    @Test
    fun supportedModesAreOffered() {
        val s = CodecSwitch(profile)
        assertNull(s.unsupported(CodecSwitch.Target("adaptive", "hq", 44100, 24)))
        assertNull(s.unsupported(CodecSwitch.Target("adaptive", "ll", 44100, 24)))
        assertNull(s.unsupported(CodecSwitch.Target("lossless", "hq", 44100, 16)))
        assertNull(s.unsupported(hq96))
        assertNotNull(s.unsupported(CodecSwitch.Target("sbc", "hq", 44100, 16)))
        assertNotNull(s.unsupported(CodecSwitch.Target("adaptive", "bad", 48000, 24)))
    }

    @Test
    fun aospProfileRefusesAptxLl() {
        val fold8 = profile.copy(aptxLlSupported = false)
        val s = CodecSwitch(fold8)
        assertNotNull(s.unsupported(CodecSwitch.Target("adaptive", "ll", 48000, 24)))
        assertNull(s.unsupported(CodecSwitch.Target("adaptive", "hq", 48000, 24)))
        assertNull(s.unsupported(CodecSwitch.Target("lossless", "hq", 44100, 16)))
    }

    @Test
    fun rateLimitedProfileOnlyAccepts48k24ForLl() {
        val fold8 = profile.copy(aptxLlMaxRateHz = 48000)
        val s = CodecSwitch(fold8)
        assertNull(s.unsupported(CodecSwitch.Target("adaptive", "ll", 48000, 24)))
        assertNotNull(s.unsupported(CodecSwitch.Target("adaptive", "ll", 96000, 24)))
        assertNotNull(s.unsupported(CodecSwitch.Target("adaptive", "ll", 44100, 24)))
        assertNotNull(s.unsupported(CodecSwitch.Target("adaptive", "ll", 48000, 16)))
        assertNull(s.unsupported(CodecSwitch.Target("adaptive", "hq", 96000, 24)))
    }

    @Test
    fun detectsSameFormatModeOnlySwitches() {
        val s = CodecSwitch(profile)
        val curHq96 = codec(7, 96000, 24, 4096)
        val curLl96 = codec(7, 96000, 24, 8192)
        // HQ <-> LL at same rate & depth needs A2dpSuspended reopen.
        assertTrue(s.isModeOnlyChange(curHq96, CodecSwitch.Target("adaptive", "ll", 96000, 24)))
        assertTrue(s.isModeOnlyChange(curLl96, hq96))
        // Rate change, family change, or same mode do not.
        assertFalse(s.isModeOnlyChange(curHq96, CodecSwitch.Target("adaptive", "ll", 48000, 24)))
        assertFalse(s.isModeOnlyChange(curHq96, hq96))
        assertFalse(s.isModeOnlyChange(codec(12, 44100, 16, 0), CodecSwitch.Target("adaptive", "ll", 44100, 24)))
        assertFalse(s.isModeOnlyChange(curHq96, CodecSwitch.Target("lossless", "hq", 44100, 16)))
        assertFalse(s.isModeOnlyChange(null, hq96))
    }

    @Test
    fun settlingOnlyAfterDoneNeverAfterFailed() {
        val s = CodecSwitch(profile)
        s.start(hq96, now = 1_000, wallMs = 10, address = "AA:BB:CC:DD:EE:FF")
        assertFalse(s.toJson(2_000)!!.getBoolean("settling"))
        assertEquals(CodecSwitch.State.DONE, s.observe(codec(7, 96000, 24, 4096), 4_000))
        assertTrue(s.toJson(4_000)!!.getBoolean("settling"))
        assertTrue(s.toJson(4_000 + CodecSwitch.SETTLE_MS - 1)!!.getBoolean("settling"))
        assertFalse(s.toJson(4_000 + CodecSwitch.SETTLE_MS)!!.getBoolean("settling"))

        // After FAILED, no settling period applies.
        val s2 = CodecSwitch(profile)
        s2.start(hq96, now = 1_000, wallMs = 10, address = "AA:BB:CC:DD:EE:FF")
        assertEquals(CodecSwitch.State.FAILED, s2.observe(codec(12, 44100, 16, 0), 1_000 + CodecSwitch.TIMEOUT_MS))
        assertNull(s2.busy(1_000 + CodecSwitch.TIMEOUT_MS))
        assertFalse(s2.toJson(1_000 + CodecSwitch.TIMEOUT_MS)!!.getBoolean("settling"))
    }

    @Test
    fun disconnectAndDeviceSwapFailPendingImmediately() {
        val s1 = CodecSwitch(profile)
        s1.requested(hq96, now = 1_000, wallMs = 10, address = "AA:BB:CC:DD:EE:FF")
        assertEquals(CodecSwitch.State.FAILED, s1.observe(null, 1_500))
        assertNull(s1.busy(1_500))

        val s2 = CodecSwitch(profile)
        s2.requested(hq96, now = 1_000, wallMs = 10, address = "AA:BB:CC:DD:EE:FF")
        val otherDevice = ActiveCodec("11:22:33:44:55:66", null, 7, 96000, 24, 4096)
        assertEquals(CodecSwitch.State.FAILED, s2.observe(otherDevice, 1_500))
        assertNull(s2.busy(1_500))
    }
}
