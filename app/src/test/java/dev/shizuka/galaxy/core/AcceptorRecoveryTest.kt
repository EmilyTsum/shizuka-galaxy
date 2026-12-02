// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcceptorRecoveryTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private fun stuck(a: String = addr) = ActiveCodec(
        address = a, name = "Air6 Pro", type = 7, sampleRateHz = 44100, bitsPerSample = 24, specific1 = 4096,
        choices = listOf(CodecChoice("adaptive", listOf(44100), listOf(24)), CodecChoice("lossless", listOf(44100), listOf(16))),
    )
    private fun healthy(a: String = addr) = ActiveCodec(
        address = a, name = "Air6 Pro", type = 7, sampleRateHz = 96000, bitsPerSample = 24, specific1 = 4096,
        choices = listOf(
            CodecChoice("adaptive", listOf(44100, 48000, 96000), listOf(24)),
            CodecChoice("sbc", listOf(44100), listOf(16)),
            CodecChoice("lossless", listOf(44100), listOf(16)),
        ),
    )

    @Test
    fun nudgesOnceAfterWaitAndResetsOnReconnect() {
        val r = AcceptorRecovery(waitMs = 2_000)
        assertFalse(r.step(stuck(), 1_000))
        assertFalse(r.step(stuck(), 2_500))
        assertTrue(r.step(stuck(), 3_000))
        // Never repeats for the same connection.
        assertFalse(r.step(stuck(), 10_000))
        // After disconnect and a fresh reconnect, it can recover again.
        assertFalse(r.step(null, 11_000))
        assertFalse(r.step(stuck(), 12_000))
        assertTrue(r.step(stuck(), 14_000))
    }

    @Test
    fun doesNotTriggerWhenNormalDiscoveryCompletes() {
        val r = AcceptorRecovery(waitMs = 2_000)
        assertFalse(r.step(stuck(), 1_000))
        assertFalse(r.step(healthy(), 1_500))
        assertFalse(r.step(healthy(), 5_000))
    }
}
