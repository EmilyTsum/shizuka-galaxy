// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM unit tests for [UiState], [LinkTelemetry], and typed [Now] parsing. */
class UiStateTest {
    @Test
    fun parsesQleaStatePrioritiesAndQualities() {
        val auto56LegacyLl = QleaState.parse(
            JSONObject(
                """{
                    "priority": "aptx_ll",
                    "quality": "auto56",
                    "le_device": {"name": "Air6 Pro", "address": "AA:BB:CC:DD:EE:01"}
                }""",
            ),
            a2dpActive = false,
        )
        assertEquals(QleaPriority.LC3_LL, auto56LegacyLl.priority)
        assertEquals(QleaQuality.AUTO56, auto56LegacyLl.quality)
        assertEquals("Air6 Pro", auto56LegacyLl.leDevice?.displayName)

        val lock6Lc3Ll = QleaState.parse(
            JSONObject("""{"priority": "lc3_ll", "quality": "lock6"}"""),
            a2dpActive = false,
        )
        assertEquals(QleaPriority.LC3_LL, lock6Lc3Ll.priority)
        assertEquals(QleaQuality.LOCK6, lock6Lc3Ll.quality)

        val fallback = QleaState.parse(JSONObject("""{"priority": "unknown", "quality": "bogus"}"""), a2dpActive = false)
        assertEquals(QleaPriority.LOSSLESS_48, fallback.priority)
        assertEquals(QleaQuality.DEFAULT, fallback.quality)
    }

    @Test
    fun parsesQleaLinkTelemetryWithBnFtAndUnacked() {
        val link = LinkState.parse(
            JSONObject(
                """{
                    "active": true,
                    "level": 6,
                    "lossless": true,
                    "bitrate_bps": 1826000,
                    "target_bps": 1900000,
                    "wifi_24ghz": false,
                    "qlea": {
                        "state": "HQ6_LOSSLESS",
                        "profile": "QLEA",
                        "qhs_level": 6,
                        "bn": 3,
                        "ft": 2,
                        "payload_bytes": 856,
                        "sample_rate_hz": 48000,
                        "rssi_avg_dbm": -52.5,
                        "lost_total": 4,
                        "unacked_total": 12,
                        "lost_asymmetric": false,
                        "lost_imbalance_per_s": 0.0,
                        "ears": [
                            {"rssi_dbm": -51, "retransmit_pct": 0.4, "lost_per_s": 0.0, "lost_total": 2, "unacked_per_s": 0.5, "unacked_total": 7},
                            {"rssi_dbm": -54, "retransmit_pct": 0.2, "lost_per_s": 0.0, "lost_total": 2, "unacked_per_s": 0.25, "unacked_total": 5}
                        ]
                    }
                }""",
            ),
        )
        assertNotNull(link)
        val q = link!!.qlea
        assertNotNull(q)
        assertEquals(1826L, link.bitrateKbps)
        assertEquals(1900L, link.targetKbps)
        assertEquals(6, q!!.qhsLevel)
        assertEquals(3, q.bn)
        assertEquals(2, q.ft)
        assertEquals(856, q.payloadBytes)
        assertEquals(12L, q.unackedTotal)
        assertEquals(0.75, q.totalUnackedPerS, 0.001)
        assertEquals(-54.0, q.minRssiDbm!!, 0.001)
    }

    @Test
    fun computesLinkHealthAcrossStates() {
        fun qleaLink(
            rssi: Double = -55.0,
            lostPerS: Double = 0.0,
            unackedPerS: Double = 0.0,
            asym: Boolean = false,
            wifi24: Boolean = false,
        ) = LinkState(
            active = true,
            level = 5,
            lossless = true,
            bitrateBps = 1740000,
            targetBps = 1740000,
            rssiDbm = null,
            wifi24Ghz = wifi24,
            qlea = QleaLinkTelemetry(
                state = "HQ5_LOSSLESS",
                profile = "QLEA",
                qhsLevel = 5,
                bn = 2,
                ft = 4,
                payloadBytes = 775,
                sampleRateHz = 48000,
                rssiAvgDbm = rssi,
                lostTotal = 0,
                unackedTotal = 0,
                lostAsymmetric = asym,
                lostImbalancePerS = null,
                ears = listOf(
                    EarTelemetry(rssi, 0.1, lostPerS, 0, unackedPerS, 0),
                    EarTelemetry(rssi, 0.1, 0.0, 0, 0.0, 0),
                ),
            ),
        )

        assertEquals(LinkHealth.GOOD, LinkTelemetry.computeLinkHealth(qleaLink()))
        assertEquals(LinkHealth.DEGRADED, LinkTelemetry.computeLinkHealth(qleaLink(unackedPerS = 0.8)))
        assertEquals(LinkHealth.DEGRADED, LinkTelemetry.computeLinkHealth(qleaLink(rssi = -80.0)))
        assertEquals(LinkHealth.DEGRADED, LinkTelemetry.computeLinkHealth(qleaLink(wifi24 = true)))
        assertEquals(LinkHealth.POOR, LinkTelemetry.computeLinkHealth(qleaLink(lostPerS = 1.0)))
        assertEquals(LinkHealth.POOR, LinkTelemetry.computeLinkHealth(qleaLink(asym = true)))
    }

    @Test
    fun formatsQhsLabelsAndEstimatesLatency() {
        assertEquals("QHS 5 (5–6)", LinkTelemetry.formatQhsLabel(5, QleaQuality.AUTO56))
        assertEquals("– (5–6)", LinkTelemetry.formatQhsLabel(null, QleaQuality.AUTO56))
        assertEquals("QHS 6 (locked)", LinkTelemetry.formatQhsLabel(6, QleaQuality.LOCK6))
        assertEquals("– (locked 6)", LinkTelemetry.formatQhsLabel(null, QleaQuality.LOCK6))
        assertEquals("QHS 4 (4–5)", LinkTelemetry.formatQhsLabel(4, QleaQuality.AUTO5))
        assertEquals("– (4–6)", LinkTelemetry.formatQhsLabel(null, QleaQuality.AUTO6))

        assertEquals(14, LinkTelemetry.estimatedLatencyMs(QleaPriority.LC3_LL))
        assertEquals(29, LinkTelemetry.estimatedLatencyMs(QleaPriority.LOSSLESS_48, ft = 2))
        assertEquals(119, LinkTelemetry.estimatedLatencyMs(QleaPriority.LOSSLESS_48, ft = 8, latency = dev.shizuka.galaxy.core.QleaLatency.NORMAL))
        assertEquals(104, LinkTelemetry.estimatedLatencyMs(QleaPriority.LOSSLESS_48, ft = 7, latency = dev.shizuka.galaxy.core.QleaLatency.LOW))
        assertEquals(104, LinkTelemetry.estimatedLatencyMs(QleaPriority.LOSSLESS_48, ft = 0, latency = dev.shizuka.galaxy.core.QleaLatency.NORMAL))
        assertEquals(104, LinkTelemetry.estimatedLatencyMs(QleaPriority.LOSSLESS_48, ft = null, latency = dev.shizuka.galaxy.core.QleaLatency.NORMAL))
        assertNull(LinkTelemetry.estimatedLatencyMs(QleaPriority.LOSSLESS_48, ft = 4))
    }

    @Test
    fun nowExposesTypedGameModeFlagsAndMigratesLegacyAptxLl() {
        val frame = JSONObject(
            """{
                "helper_running": true,
                "helper_status": {
                    "features": {"qlea": {"phase": "on", "pending_apply": false}},
                    "qlea": {
                        "priority": "aptx_ll",
                        "quality": "auto56",
                        "le_device": {"name": "Air6 Pro", "address": "AA:BB:CC:DD:EE:01"}
                    }
                }
            }""",
        )
        val n = Now(frame)
        assertEquals(QleaPriority.LC3_LL, n.lePriorityEnum)
        assertEquals("lc3_ll", n.lePriority)
        assertEquals(QleaQuality.AUTO56, n.leQuality)
        assertFalse(n.leUsesAptx)
        assertTrue(n.leGameMode)
    }

    @Test
    fun parsesLegacyQhsKeyFallback() {
        val adaptive6 = QleaState.parse(JSONObject("""{"priority": "48k", "qhs": "qhs6_adaptive"}"""), a2dpActive = false)
        assertEquals(QleaQuality.AUTO6, adaptive6.quality)

        val lock4 = QleaState.parse(JSONObject("""{"qhs": "qhs4"}"""), a2dpActive = false)
        assertEquals(QleaQuality.LOCK4, lock4.quality)

        val lock3 = QleaState.parse(JSONObject("""{"qhs": "qhs3"}"""), a2dpActive = false)
        assertEquals(QleaQuality.LOCK3, lock3.quality)

        // Modern "quality" key takes precedence over legacy "qhs" when both are present.
        val both = QleaState.parse(JSONObject("""{"quality": "auto56", "qhs": "qhs4"}"""), a2dpActive = false)
        assertEquals(QleaQuality.AUTO56, both.quality)
    }
}
