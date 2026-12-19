// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QleaSettingsTest {
    @Test
    fun priorityMetadataAndParsing() {
        assertEquals(QleaPriority.LC3_LL, QleaPriority.parse("lc3_ll"))
        assertEquals(QleaPriority.LC3_LL, QleaPriority.parse("aptx_ll"))
        assertEquals(QleaPriority.LC3_LL, QleaPriority.parse("APTX_LL"))
        assertNull(QleaPriority.parse("unknown"))

        assertTrue(QleaPriority.LOSSLESS_48.isAptx)
        assertFalse(QleaPriority.LOSSLESS_48.isLowLatency)
        assertTrue(QleaPriority.LOSSLESS_48.needsDspConfig)

        assertTrue(QleaPriority.HQ_96.isAptx)
        assertFalse(QleaPriority.HQ_96.isLowLatency)
        assertTrue(QleaPriority.HQ_96.needsDspConfig)

        assertFalse(QleaPriority.LC3_LL.isAptx)
        assertTrue(QleaPriority.LC3_LL.isLowLatency)
        assertFalse(QleaPriority.LC3_LL.needsDspConfig)

        assertFalse(QleaPriority.LC3.isAptx)
        assertFalse(QleaPriority.LC3.isLowLatency)
        assertFalse(QleaPriority.LC3.needsDspConfig)
    }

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

    @Test
    fun renderConfigUsesStrictKeyEqualsValueWithoutSpaces() {
        val strictKeyValue = Regex("^[A-Za-z0-9_.]+=[A-Za-z0-9_.-]+$")
        for (quality in QleaQuality.entries) {
            val rendered = QleaSettings(quality = quality).renderConfig()
            assertEquals(quality.configText(), rendered)
            val lines = rendered.lines().filter { it.isNotEmpty() }
            assertEquals("# shizuka", lines.first())
            for (line in lines.drop(1)) {
                assertTrue(
                    "Non-strict config line for ${quality.key}: '$line'",
                    strictKeyValue.matches(line),
                )
            }
            assertTrue(lines.contains("global_settings.dynamic_ft=0"))
            assertFalse(lines.any { it.contains("dynamic_ft=1") })
        }
    }

    @Test
    fun renderConfigEmitsExactBlocksPerMode() {
        assertEquals(
            listOf(
                "# shizuka",
                "global_settings.dynamic_ft=0",
                "global_settings.max_qhs=5",
                "HQ3_UP.hold_ms=3000",
                "HQ3_UP.avgPer=60",
                "HQ4_LOSSLESS_UP.hold_ms=5000",
                "HQ4_LOSSLESS_UP.instPer=60",
                "HQ4_LOSSLESS_UP.avgPer=200",
                "HQ4_LOSSLESS_UP.longPer=0",
                "HQ4_LOSSLESS_UP.rssi=-78",
                "HQ4_LOSSLESS_DOWN.hold_ms=5000",
                "HQ4_LOSSLESS_DOWN.instPer=0",
                "HQ4_LOSSLESS_DOWN.avgPer=10000",
                "HQ4_LOSSLESS_DOWN.longPer=0",
                "HQ4_LOSSLESS_DOWN.rssi=-95",
                "HQ5_LOSSLESS_DOWN.hold_ms=5000",
                "HQ5_LOSSLESS_DOWN.instPer=0",
                "HQ5_LOSSLESS_DOWN.avgPer=10000",
                "HQ5_LOSSLESS_DOWN.longPer=0",
                "HQ5_LOSSLESS_DOWN.rssi=-92",
            ),
            QleaSettings(quality = QleaQuality.AUTO5).renderConfig().lines().filter { it.isNotEmpty() },
        )

        val expectedAuto6Tail = listOf(
            "HQ3_UP.hold_ms=3000",
            "HQ3_UP.avgPer=60",
            "HQ4_LOSSLESS_UP.hold_ms=5000",
            "HQ4_LOSSLESS_UP.instPer=60",
            "HQ4_LOSSLESS_UP.avgPer=200",
            "HQ4_LOSSLESS_UP.longPer=0",
            "HQ4_LOSSLESS_UP.rssi=-78",
            "HQ4_LOSSLESS_DOWN.hold_ms=5000",
            "HQ4_LOSSLESS_DOWN.instPer=0",
            "HQ4_LOSSLESS_DOWN.avgPer=10000",
            "HQ4_LOSSLESS_DOWN.longPer=0",
            "HQ4_LOSSLESS_DOWN.rssi=-95",
            "HQ5_LOSSLESS_DOWN.hold_ms=5000",
            "HQ5_LOSSLESS_DOWN.instPer=0",
            "HQ5_LOSSLESS_DOWN.avgPer=10000",
            "HQ5_LOSSLESS_DOWN.longPer=0",
            "HQ5_LOSSLESS_DOWN.rssi=-92",
            "HQ5_LOSSLESS_UP.hold_ms=5000",
            "HQ5_LOSSLESS_UP.instPer=60",
            "HQ5_LOSSLESS_UP.avgPer=200",
            "HQ6_LOSSLESS_DOWN.hold_ms=3000",
            "HQ6_LOSSLESS_DOWN.instPer=0",
            "HQ6_LOSSLESS_DOWN.avgPer=10000",
            "HQ6_LOSSLESS_DOWN.longPer=0",
            "HQ6_LOSSLESS_DOWN.rssi=-83",
        )

        assertEquals(
            listOf(
                "# shizuka",
                "global_settings.dynamic_ft=0",
                "global_settings.rolling_instant_threshold=100",
                "global_settings.max_qhs=6",
            ) + expectedAuto6Tail,
            QleaSettings(quality = QleaQuality.AUTO6).renderConfig().lines().filter { it.isNotEmpty() },
        )

        assertEquals(QleaQuality.AUTO56, QleaQuality.parse("auto56"))
        assertEquals(QleaQuality.AUTO56, QleaQuality.parse("AUTO56"))
        assertFalse(QleaQuality.AUTO56.locked)
        assertEquals(5, QleaQuality.AUTO56.minQhs)
        assertEquals(6, QleaQuality.AUTO56.maxQhs)
        assertNull(QleaQuality.AUTO56.startQhs)
        assertEquals(
            listOf(
                "# shizuka",
                "global_settings.dynamic_ft=0",
                "global_settings.rolling_instant_threshold=100",
                "global_settings.min_qhs=5",
                "global_settings.max_qhs=6",
            ) + expectedAuto6Tail,
            QleaSettings(quality = QleaQuality.AUTO56).renderConfig().lines().filter { it.isNotEmpty() },
        )

        for (withRolling in listOf(QleaQuality.AUTO6, QleaQuality.AUTO56)) {
            assertTrue(withRolling.configText().contains("global_settings.rolling_instant_threshold=100"))
        }
        for (other in listOf(QleaQuality.AUTO5, QleaQuality.LOCK6, QleaQuality.LOCK5, QleaQuality.LOCK4, QleaQuality.LOCK3)) {
            assertFalse(other.configText().contains("rolling_instant_threshold"))
        }

        assertEquals(QleaQuality.LOCK6, QleaQuality.parse("lock6"))
        assertEquals(QleaQuality.LOCK6, QleaQuality.parse("LOCK6"))

        for (locked in listOf(QleaQuality.LOCK6, QleaQuality.LOCK5, QleaQuality.LOCK4, QleaQuality.LOCK3)) {
            val n = locked.maxQhs
            assertEquals(
                listOf(
                    "# shizuka",
                    "global_settings.dynamic_ft=0",
                    "global_settings.min_qhs=$n",
                    "global_settings.max_qhs=$n",
                    "global_settings.force_qhs=$n",
                ),
                QleaSettings(quality = locked).renderConfig().lines().filter { it.isNotEmpty() },
            )
        }
    }

    @Test
    fun latencyParsesAndRoundTrips() {
        assertEquals(QleaLatency.NORMAL, QleaLatency.parse("normal"))
        assertEquals(QleaLatency.LOW, QleaLatency.parse("LOW"))
        assertEquals(QleaLatency.ULTRA, QleaLatency.parse("ultra"))
        assertNull(QleaLatency.parse("bogus"))
        assertNull(QleaLatency.parse(null))

        for (lat in QleaLatency.entries) {
            val s = QleaSettings(priority = QleaPriority.LOSSLESS_48, quality = QleaQuality.LOCK5, latency = lat)
            val parsed = QleaSettings.parse(s.toJson())
            assertEquals(lat, parsed.latency)
        }
        // Missing or non-string latency falls back cleanly to NORMAL.
        assertEquals(QleaLatency.NORMAL, QleaSettings.parse(org.json.JSONObject("""{"priority":"48k","quality":"lock5"}""")).latency)
        assertEquals(QleaLatency.NORMAL, QleaSettings.parse(org.json.JSONObject("""{"priority":123,"quality":true,"latency":42}""")).latency)
    }
}
