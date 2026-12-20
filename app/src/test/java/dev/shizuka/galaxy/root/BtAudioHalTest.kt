// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BtAudioHalTest {
    @Test
    fun classifyServiceListDistinguishesSehAospBothAndUnknown() {
        assertEquals(
            BtAudioHal.Kind.SEH,
            BtAudioHal.classifyServiceList(
                "469\t${BtAudioHal.SEH_SERVICE}/default: [${BtAudioHal.SEH_SERVICE}]\n",
            ),
        )
        assertEquals(
            BtAudioHal.Kind.AOSP,
            BtAudioHal.classifyServiceList(
                "120\t${BtAudioHal.AOSP_SERVICE}/default: [${BtAudioHal.AOSP_SERVICE}]\n",
            ),
        )
        assertEquals(
            BtAudioHal.Kind.BOTH,
            BtAudioHal.classifyServiceList(
                "${BtAudioHal.SEH_SERVICE}/default\n${BtAudioHal.AOSP_SERVICE}/default\n",
            ),
        )
        assertEquals(BtAudioHal.Kind.UNKNOWN, BtAudioHal.classifyServiceList("other.service/default\n"))
        assertEquals(BtAudioHal.Kind.UNKNOWN, BtAudioHal.classifyServiceList(""))
    }

    @Test
    fun detectReliesOnServiceListEvenWhenBothLibrariesExist() {
        val result = BtAudioHal.detect(
            serviceListRunner = { "469\t${BtAudioHal.SEH_SERVICE}/default" },
            fileExists = { it == BtAudioHal.SEH_LIB || it == BtAudioHal.AOSP_LIB },
        )
        assertEquals(BtAudioHal.Kind.SEH, result.kind)
        assertTrue(result.sehService)
        assertFalse(result.aospService)
        assertTrue(result.sehLibExists)
        assertTrue(result.aospLibExists)
        assertEquals("seh (services=[seh], libs=[seh, aosp])", result.summary())
    }

    @Test
    fun detectReportsAospAndUnknownCleanly() {
        val aosp = BtAudioHal.detect(
            serviceListRunner = { "${BtAudioHal.AOSP_SERVICE}/default" },
            fileExists = { it == BtAudioHal.AOSP_LIB },
        )
        assertEquals(BtAudioHal.Kind.AOSP, aosp.kind)
        assertEquals("aosp (services=[aosp], libs=[aosp])", aosp.summary())

        val unknown = BtAudioHal.detect(
            serviceListRunner = { throw RuntimeException("service list failed") },
            fileExists = { false },
        )
        assertEquals(BtAudioHal.Kind.UNKNOWN, unknown.kind)
        assertEquals("unknown (services=[none], libs=[])", unknown.summary())
    }

    @Test
    fun kindOfProfileRespectsExplicitFieldAndFallsBackToPath() {
        assertEquals(BtAudioHal.Kind.AOSP, BtAudioHal.kindOfProfile("aosp", BtAudioHal.SEH_LIB))
        assertEquals(BtAudioHal.Kind.SEH, BtAudioHal.kindOfProfile("SEH", BtAudioHal.AOSP_LIB))
        assertEquals(BtAudioHal.Kind.AOSP, BtAudioHal.kindOfProfile(null, BtAudioHal.AOSP_LIB))
        assertEquals(BtAudioHal.Kind.SEH, BtAudioHal.kindOfProfile(null, BtAudioHal.SEH_LIB))
        assertEquals(BtAudioHal.Kind.SEH, BtAudioHal.kindOfProfile(null, null))
    }
}
