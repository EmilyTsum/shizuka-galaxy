// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QleaSettingsTest {
    @Test
    fun parsesLegacyQualityKeys() {
        assertEquals(QleaQuality.AUTO5, QleaQuality.parse("qhs5"))
        assertEquals(QleaQuality.AUTO6, QleaQuality.parse("qhs6_adaptive"))
        assertEquals(QleaQuality.LOCK4, QleaQuality.parse("qhs4"))
        assertEquals(QleaQuality.LOCK3, QleaQuality.parse("qhs3"))
        assertEquals(QleaQuality.AUTO6, QleaQuality.parse("QHS6_ADAPTIVE"))
        assertNull(QleaQuality.parse("unknown"))
        assertNull(QleaQuality.parse(null))
    }

    @Test
    fun legacyQhsJsonKeyFallbackAndQualityPrecedence() {
        val legacyOnly = QleaSettings.parse(JSONObject("""{"priority": "96k", "qhs": "qhs4"}"""))
        assertEquals(QleaSettings(QleaPriority.HQ_96, QleaQuality.LOCK4), legacyOnly)

        val qualityWinsOverQhs = QleaSettings.parse(
            JSONObject("""{"priority": "48k", "quality": "lock5", "qhs": "qhs3"}"""),
        )
        assertEquals(QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.LOCK5), qualityWinsOverQhs)

        val qualityLegacyValueWinsOverQhs = QleaSettings.parse(
            JSONObject("""{"quality": "qhs6_adaptive", "qhs": "qhs3"}"""),
        )
        assertEquals(QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.AUTO6), qualityLegacyValueWinsOverQhs)
    }

    @Test
    fun invalidOrMissingValuesFallBackToDefaults() {
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.AUTO5),
            QleaSettings.parse(null),
        )
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.AUTO5),
            QleaSettings.parse(JSONObject()),
        )
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.AUTO5),
            QleaSettings.parse(JSONObject("""{"priority": "bogus", "quality": "bogus"}""")),
        )
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.AUTO5),
            QleaSettings.parse(JSONObject("""{"priority": "", "qhs": "qhs99"}""")),
        )
    }

    @Test
    fun roundTripsAllPriorityAndQualityCombinations() {
        for (priority in QleaPriority.entries) {
            for (quality in QleaQuality.entries) {
                val original = QleaSettings(priority, quality)
                val parsed = QleaSettings.parse(original.toJson())
                assertEquals(original, parsed)
            }
        }
    }
}
