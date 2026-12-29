// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FeatureLabelsTest {
    private val titles = mapOf(
        "aptx" to "aptX Adaptive",
        "quality_lock" to "Quality lock",
        "controller_fw" to "Controller firmware",
        "qhs" to "QHS",
        "qlea" to "QLEA",
    )

    private fun humanize(text: String) = FeatureLabels.humanize(text) { titles.getValue(it) }

    @Test
    fun leavesFeatureKeysInsidePathsAlone() {
        assertEquals(
            "copy hmtbtfw20.tlv from Xiaomi 17 to /data/adb/shizuka_galaxy/import/controller_fw",
            humanize("copy hmtbtfw20.tlv from Xiaomi 17 to /data/adb/shizuka_galaxy/import/controller_fw"),
        )
        assertEquals(
            "/data/adb/shizuka_galaxy/import/controller_fw does not contain a matched profiled pair",
            humanize("/data/adb/shizuka_galaxy/import/controller_fw does not contain a matched profiled pair"),
        )
    }

    @Test
    fun replacesStandaloneFeatureKeys() {
        assertEquals("turn QHS or Controller firmware on first", humanize("turn qhs or controller_fw on first"))
        assertEquals(
            "Controller firmware: copy hmtbtfw20.tlv to /data/adb/shizuka_galaxy/import/controller_fw",
            humanize("controller_fw: copy hmtbtfw20.tlv to /data/adb/shizuka_galaxy/import/controller_fw"),
        )
        assertEquals("QHS is on, QLEA and Quality lock are off", humanize("qhs is on, qlea and quality_lock are off"))
    }

    @Test
    fun doesNotMatchKeysInsideLongerIdentifiers() {
        assertEquals(
            "my_controller_fw controller_fw2 is not Controller firmware",
            humanize("my_controller_fw controller_fw2 is not controller_fw"),
        )
    }
}
