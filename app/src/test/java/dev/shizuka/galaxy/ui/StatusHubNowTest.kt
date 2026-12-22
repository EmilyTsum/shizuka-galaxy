// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for [Now].
 *
 * Note: [StatusHub.rememberLeFormat] and [StatusHub.holdLeGameMode] cannot be exercised in a
 * zero-refactor JVM test because [StatusHub] eagerly initializes `Handler(Looper.getMainLooper())`
 * in its singleton `<clinit>`, which throws on the unmocked `android.jar` stub.
 */
class StatusHubNowTest {
    private fun statusFrame(helperStatus: JSONObject? = null): JSONObject = JSONObject().apply {
        put("helper_running", helperStatus != null)
        if (helperStatus != null) put("helper_status", helperStatus)
    }

    @Test
    fun devicePrecedenceAndNameFallback() {
        val both = Now(
            statusFrame(
                JSONObject(
                    """{
                        "device": {"name": "Classic Buds", "address": "AA:BB:CC:DD:EE:01"},
                        "qlea": {"le_device": {"name": "LE Buds", "address": "AA:BB:CC:DD:EE:02"}}
                    }""",
                ),
            ),
        )
        assertNotNull(both.dev)
        assertNull(both.leDev)
        assertTrue(both.connected)
        assertEquals("Classic Buds", both.name)
        assertEquals("AA:BB:CC:DD:EE:01", both.address)

        val leOnlyWithAddressFallback = Now(
            statusFrame(
                JSONObject(
                    """{
                        "qlea": {"le_device": {"address": "AA:BB:CC:DD:EE:02"}}
                    }""",
                ),
            ),
        )
        assertNull(leOnlyWithAddressFallback.dev)
        assertNotNull(leOnlyWithAddressFallback.leDev)
        assertTrue(leOnlyWithAddressFallback.connected)
        assertEquals("AA:BB:CC:DD:EE:02", leOnlyWithAddressFallback.name)
        assertEquals("AA:BB:CC:DD:EE:02", leOnlyWithAddressFallback.address)

        val a2dpAddressFallback = Now(
            statusFrame(
                JSONObject("""{"device": {"name": "", "address": "11:22:33:44:55:66"}}"""),
            ),
        )
        assertEquals("11:22:33:44:55:66", a2dpAddressFallback.name)

        val none = Now(statusFrame(JSONObject()))
        assertFalse(none.connected)
        assertNull(none.name)
        assertNull(none.address)
    }

    @Test
    fun qleaOnRequiresActivePhaseAndNotPendingApply() {
        val active = Now(
            statusFrame(
                JSONObject("""{"features": {"qlea": {"phase": "on", "pending_apply": false}}}"""),
            ),
        )
        assertTrue(active.qleaOn)

        val off = Now(
            statusFrame(
                JSONObject("""{"features": {"qlea": {"phase": "off", "pending_apply": false}}}"""),
            ),
        )
        assertFalse(off.qleaOn)

        val pending = Now(
            statusFrame(
                JSONObject("""{"features": {"qlea": {"phase": "on", "pending_apply": true}}}"""),
            ),
        )
        assertFalse(pending.qleaOn)

        val missing = Now(statusFrame(JSONObject()))
        assertFalse(missing.qleaOn)
    }

    @Test
    fun leGameModeAndLeUsesAptx() {
        fun frame(qleaOn: Boolean, priority: String?): Now {
            val helper = JSONObject()
            if (qleaOn) {
                helper.put("features", JSONObject().put("qlea", JSONObject().put("phase", "on")))
            } else {
                helper.put("features", JSONObject().put("qlea", JSONObject().put("phase", "off")))
            }
            if (priority != null) {
                helper.put("qlea", JSONObject().put("priority", priority))
            }
            return Now(statusFrame(helper))
        }

        val default48k = frame(qleaOn = true, priority = null)
        assertEquals("48k", default48k.lePriority)
        assertFalse(default48k.leGameMode)
        assertTrue(default48k.leUsesAptx)

        val hq96 = frame(qleaOn = true, priority = "96k")
        assertFalse(hq96.leGameMode)
        assertTrue(hq96.leUsesAptx)

        val game = frame(qleaOn = true, priority = "lc3_ll")
        assertTrue(game.leGameMode)
        assertFalse(game.leUsesAptx)

        val stockLc3 = frame(qleaOn = true, priority = "lc3")
        assertFalse(stockLc3.leGameMode)
        assertFalse(stockLc3.leUsesAptx)

        val offGame = frame(qleaOn = false, priority = "lc3_ll")
        assertFalse(offGame.leGameMode)
        assertFalse(offGame.leUsesAptx)

        val offAptx = frame(qleaOn = false, priority = "48k")
        assertFalse(offAptx.leGameMode)
        assertFalse(offAptx.leUsesAptx)
    }

    @Test
    fun lockHeldOnlyWhenQualityLockGraphIsOk() {
        val held = Now(
            statusFrame(
                JSONObject("""{"quality_lock": {"graph": "ok", "level": 5}}"""),
            ),
        )
        assertEquals(5, held.lockHeld)

        val notOk = Now(
            statusFrame(
                JSONObject("""{"quality_lock": {"graph": "idle", "level": 5}}"""),
            ),
        )
        assertEquals(0, notOk.lockHeld)

        val missing = Now(statusFrame(JSONObject()))
        assertEquals(0, missing.lockHeld)
    }

    @Test
    fun aptxLlSupportedDefaultsToTrueAndHonorsHelperFlag() {
        assertTrue(Now(statusFrame(JSONObject())).aptxLlSupported)
        val fold8 = Now(statusFrame(JSONObject("""{"aptx_ll_supported": false}""")))
        assertFalse(fold8.aptxLlSupported)
    }
}
