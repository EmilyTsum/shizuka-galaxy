// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ControllerRssiTest {
    @Test
    fun parsesRawRssiReply() {
        // 00 01 03 00 cd -> status=0, subop=1, handle=0x0003, rssi=-51 dBm
        val ok = byteArrayOf(0x00, 0x01, 0x03, 0x00, 0xcd.toByte())
        assertEquals(-51, ControllerRssi.parseRawRssi(ok, expectedHandle = 0x0003))
        assertNull(ControllerRssi.parseRawRssi(ok, expectedHandle = 0x0004))
        // status=0x02 (Unknown Connection Identifier)
        assertNull(ControllerRssi.parseRawRssi(byteArrayOf(0x02, 0x01, 0x03, 0x00, 0x00), expectedHandle = 0x0003))
    }

    @Test
    fun parsesBrEdrAclHandleFromDumpsys() {
        val dump = """
            shim::acl peer:xx:xx:xx:xx:ee:ff[PUBLIC_DEVICE_ADDRESS(0x00)] handle:0x0005 teardown_time:2026-12-02
            shim::acl remote_addr:xx:xx:xx:xx:ee:ff[public][BT_TRANSPORT_BR_EDR] handle:0x0003
        """.trimIndent()
        assertEquals(0x0003, ControllerRssi.parseAclHandle(dump, "AA:BB:CC:DD:EE:FF"))
        assertNull(ControllerRssi.parseAclHandle(dump, "11:22:33:44:55:66"))
    }

    @Test
    fun parseAclHandlePrefersMostRecentAndIgnoresCase() {
        val dump = """
            shim::acl remote_addr:xx:xx:xx:xx:ee:ff[public][BT_TRANSPORT_BR_EDR] handle:0x0002
            shim::acl remote_addr:xx:xx:xx:xx:EE:FF[PUBLIC][BT_TRANSPORT_BR_EDR] handle:0x000b
        """.trimIndent()
        assertEquals(0x000b, ControllerRssi.parseAclHandle(dump, "aa:bb:cc:dd:ee:ff"))
        assertEquals(0x000b, ControllerRssi.parseAclHandle(dump, "AA:BB:CC:DD:EE:FF"))
    }
}
