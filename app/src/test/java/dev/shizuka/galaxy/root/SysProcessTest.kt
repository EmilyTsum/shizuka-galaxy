// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SysProcessTest {
    @Test
    fun runProcessCapturesOutputAndExitCode() {
        val out = Sys.runProcess(ProcessBuilder("sh", "-c", "echo hello && echo err >&2"), 2_000L)
        assertEquals(0, out.code)
        assertTrue(out.text.contains("hello"))
        assertTrue(out.text.contains("err"))
    }

    @Test
    fun runProcessEnforcesTimeoutWhenChildHoldsStdoutOpen() {
        val start = System.nanoTime()
        val out = Sys.runProcess(ProcessBuilder("sh", "-c", "echo partial; sleep 30"), 250L, "timed out")
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertEquals(-1, out.code)
        assertEquals("timed out", out.text)
        assertTrue("expected timeout under 3000ms, took ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    @Test
    fun transportSwitchJsonMatchesContract() {
        val pending = HelperMain.TransportSwitchState(
            address = "AA:BB:CC:DD:EE:FF",
            name = "Air6 Pro",
            target = "a2dp",
            state = "pending",
            error = null,
            startedAtMs = 1000L,
        ).toJson()
        assertEquals("AA:BB:CC:DD:EE:FF", pending.getString("address"))
        assertEquals("Air6 Pro", pending.getString("name"))
        assertEquals("a2dp", pending.getString("target"))
        assertEquals("pending", pending.getString("state"))
        assertEquals(JSONObject.NULL, pending.get("error"))

        val failed = HelperMain.TransportSwitchState(
            address = "AA:BB:CC:DD:EE:FF",
            name = null,
            target = "le",
            state = "failed",
            error = "timed out waiting for le",
            startedAtMs = 1000L,
        ).toJson()
        assertEquals(JSONObject.NULL, failed.get("name"))
        assertEquals("le", failed.getString("target"))
        assertEquals("failed", failed.getString("state"))
        assertEquals("timed out waiting for le", failed.getString("error"))
    }
}
