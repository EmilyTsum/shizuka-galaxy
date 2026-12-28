// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityLockSettingsTest {
    @Test
    fun statusNotificationDefaultsFalseAndRoundTrips() {
        val legacy = QualityLockSettings.parse("""{"schema":1,"quality_lock":{"AA:BB:CC:DD:EE:FF":{"hq96":5}}}""")
        assertFalse(legacy.statusNotification)
        assertEquals(5, legacy.level("aa:bb:cc:dd:ee:ff", LockMode.HQ96))

        val enabled = legacy.withStatusNotification(true)
        assertTrue(enabled.statusNotification)
        val parsed = QualityLockSettings.parse(enabled.toJson().toString())
        assertTrue(parsed.statusNotification)
        assertEquals(5, parsed.level("AA:BB:CC:DD:EE:FF", LockMode.HQ96))

        val disabled = parsed.withStatusNotification(false)
        assertFalse(QualityLockSettings.parse(disabled.toJson().toString()).statusNotification)
    }

    @Test
    fun autoLosslessDefaultsFalseAndRoundTrips() {
        val legacy = QualityLockSettings.parse("""{"schema":1}""")
        assertFalse(legacy.autoLossless)

        val enabled = legacy.withAutoLossless(true)
        assertTrue(enabled.autoLossless)
        assertTrue(QualityLockSettings.parse(enabled.toJson().toString()).autoLossless)
        assertFalse(QualityLockSettings.parse(enabled.withAutoLossless(false).toJson().toString()).autoLossless)
    }
}
