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
    fun parsesLockedAndLegacyQualityKeys() {
        assertEquals(QleaQuality.LOCK6, QleaQuality.parse("lock6"))
        assertEquals(QleaQuality.LOCK6, QleaQuality.parse("LOCK6"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("lock5"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("auto56"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("AUTO56"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("auto6"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("auto5"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("qhs5"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("qhs6_adaptive"))
        assertEquals(QleaQuality.LOCK5, QleaQuality.parse("QHS6_ADAPTIVE"))
        assertEquals(QleaQuality.LOCK4, QleaQuality.parse("lock4"))
        assertEquals(QleaQuality.LOCK4, QleaQuality.parse("qhs4"))
        assertEquals(QleaQuality.LOCK3, QleaQuality.parse("lock3"))
        assertEquals(QleaQuality.LOCK3, QleaQuality.parse("qhs3"))
        assertNull(QleaQuality.parse("unknown"))
        assertNull(QleaQuality.parse(null))
    }

    @Test
    fun legacyQhsJsonKeyFallbackAndQualityPrecedence() {
        val legacyOnly = QleaSettings.parse(JSONObject("""{"priority": "96k", "qhs": "qhs4"}"""))
        assertEquals(QleaSettings(QleaPriority.HQ_96, QleaQuality.LOCK4), legacyOnly)

        val qualityWinsOverQhs = QleaSettings.parse(
            JSONObject("""{"priority": "48k", "quality": "lock6", "qhs": "qhs3"}"""),
        )
        assertEquals(QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.LOCK6), qualityWinsOverQhs)

        val qualityLegacyValueWinsOverQhs = QleaSettings.parse(
            JSONObject("""{"quality": "qhs6_adaptive", "qhs": "qhs3"}"""),
        )
        assertEquals(QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.LOCK5), qualityLegacyValueWinsOverQhs)
    }

    @Test
    fun invalidOrMissingValuesFallBackToDefaults() {
        assertEquals(QleaQuality.LOCK5, QleaQuality.DEFAULT)
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.LOCK5),
            QleaSettings.parse(null),
        )
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.LOCK5),
            QleaSettings.parse(JSONObject()),
        )
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.LOCK5),
            QleaSettings.parse(JSONObject("""{"priority": "bogus", "quality": "bogus"}""")),
        )
        assertEquals(
            QleaSettings(QleaPriority.LOSSLESS_48, QleaQuality.LOCK5),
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
            assertFalse(rendered.contains("rolling_instant_threshold"))
        }
    }

    @Test
    fun renderConfigEmitsLockedBlocks() {
        for (locked in QleaQuality.entries) {
            assertTrue(locked.locked)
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
        assertEquals(QleaLatency.HIGH, QleaLatency.parse("high"))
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
        assertEquals(QleaLatency.NORMAL, QleaSettings.parse(JSONObject("""{"priority":"48k","quality":"lock5"}""")).latency)
        assertEquals(QleaLatency.NORMAL, QleaSettings.parse(JSONObject("""{"priority":123,"quality":true,"latency":42}""")).latency)
    }

    @Test
    fun lowAndUltraLatencyCapQhs6ToLock5() {
        for (lat in listOf(QleaLatency.LOW, QleaLatency.ULTRA)) {
            assertEquals(QleaQuality.LOCK5, QleaQuality.LOCK6.cappedFor(lat))
            assertEquals(QleaQuality.LOCK5, QleaQuality.LOCK5.cappedFor(lat))
            assertEquals(QleaQuality.LOCK4, QleaQuality.LOCK4.cappedFor(lat))
            assertEquals(QleaQuality.LOCK3, QleaQuality.LOCK3.cappedFor(lat))

            val lockCfg = QleaSettings(quality = QleaQuality.LOCK6, latency = lat).renderConfig()
            assertTrue(lockCfg.contains("global_settings.min_qhs=5"))
            assertTrue(lockCfg.contains("global_settings.max_qhs=5"))
            assertTrue(lockCfg.contains("global_settings.force_qhs=5"))
        }
        assertEquals(QleaQuality.LOCK6, QleaQuality.LOCK6.cappedFor(QleaLatency.HIGH))
        assertEquals(QleaQuality.LOCK6, QleaQuality.LOCK6.cappedFor(QleaLatency.NORMAL))
        assertEquals(QleaQuality.LOCK6, QleaQuality.LOCK6.cappedFor(QleaLatency.BALANCED))
    }
}
