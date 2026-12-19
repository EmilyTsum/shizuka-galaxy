// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.numbers
import java.util.Locale
import org.json.JSONObject

/**
 * The link while streaming: a color-coded Link Health hero card with compact
 * telemetry pills (QHS, BN, FT/latency, PDU, unacked), detailed metric rows
 * (RSSI, bitrate, nominal/target, QHS, retransmits, losses per earbud), and
 * the last 20 seconds as 10 Hz graphs.
 */
internal class SignalFragment : ShizukaFragment() {
    override val highRefreshRate: Boolean get() = true
    private lateinit var text: StatusText
    private lateinit var nowCategory: PreferenceCategory
    private lateinit var hero: LinkHeroPreference
    private lateinit var rssiRow: Preference
    private lateinit var bitrateRow: Preference
    private lateinit var targetRow: Preference
    private lateinit var qhsRow: Preference
    private lateinit var retransmitRow: Preference
    private lateinit var lostRow: Preference
    private lateinit var asymLostRow: Preference
    private lateinit var wifiRow: Preference
    private lateinit var graphCategory: PreferenceCategory
    private lateinit var graph: LinkGraphPreference
    private lateinit var idleCategory: PreferenceCategory
    private lateinit var idleRow: Preference

    override fun build() {
        text = StatusText(requireContext())
        nowCategory = category(R.string.section_signal_now)
        hero = LinkHeroPreference(preferenceManager.context).also { nowCategory.addPreference(it) }
        rssiRow = row(nowCategory, R.string.signal_rssi)
        bitrateRow = row(nowCategory, R.string.signal_bitrate)
        targetRow = row(nowCategory, R.string.signal_target)
        qhsRow = row(nowCategory, R.string.signal_qhs)
        retransmitRow = row(nowCategory, R.string.signal_retransmit)
        lostRow = row(nowCategory, R.string.signal_lost)
        asymLostRow = row(nowCategory, R.string.signal_asym_lost_title)
        wifiRow = row(nowCategory, R.string.signal_wifi_title).apply { setSummary(R.string.signal_wifi_summary) }
        graphCategory = category(R.string.section_signal_graph)
        graph = LinkGraphPreference(preferenceManager.context).also { graphCategory.addPreference(it) }
        idleCategory = category()
        idleRow = row(idleCategory, R.string.signal_idle_title)
        for (p in listOf(nowCategory, graphCategory)) p.isVisible = false
    }

    override fun show(n: Now) {
        setSubtitle(n.name)
        val link = n.linkState?.takeIf { n.running && n.connected && it.active }
        nowCategory.isVisible = link != null
        graphCategory.isVisible = link != null
        idleCategory.isVisible = link == null
        if (link == null) {
            val err = n.linkError
            if (err != null) {
                idleRow.setTitle(R.string.signal_error_title)
                idleRow.summary = FeatureLabels.humanize(requireContext(), err)
            } else {
                idleRow.setTitle(R.string.signal_idle_title)
                idleRow.setSummary(if (n.connected) R.string.signal_idle else R.string.quality_none_summary)
            }
            return
        }
        val q = link.qlea
        val noRssi = getString(if (n.lockHeld > 0) R.string.link_no_rssi_locked else R.string.link_no_rssi)
        val kbps = link.bitrateKbps
        val targetKbps = link.targetKbps

        val health = LinkTelemetry.computeLinkHealth(link)
        val headline = kbps?.let { getString(R.string.kbps, it) } ?: text.playing(n)
        val pills = buildList {
            if (q != null) {
                add(LinkHeroPreference.Pill(formatLocalizedQhs(q.qhsLevel, n.leQuality.cappedFor(n.leLatency))))
                if (link.lossless) add(LinkHeroPreference.Pill(getString(R.string.pill_lossless)))
                q.bn?.let { add(LinkHeroPreference.Pill(getString(R.string.pill_bn, it))) }
                val effectiveFt = q.ft ?: if (n.lePriorityEnum == QleaPriority.LC3_LL) 2 else n.leLatency.ft
                add(LinkHeroPreference.Pill(getString(R.string.pill_ft, effectiveFt)))
                LinkTelemetry.estimatedLatencyMs(n.lePriorityEnum, q.ft, n.leLatency)?.let { ms ->
                    add(LinkHeroPreference.Pill(getString(R.string.pill_latency_ms, ms)))
                }
                q.payloadBytes?.let { add(LinkHeroPreference.Pill(getString(R.string.pill_pdu_bytes, it))) }
                if (q.unackedTotal > 0L) {
                    add(LinkHeroPreference.Pill(getString(R.string.pill_unacked, q.unackedTotal), warn = true))
                }
            } else {
                link.level?.let { add(LinkHeroPreference.Pill(getString(R.string.quality_level, it))) }
                if (link.lossless) add(LinkHeroPreference.Pill(getString(R.string.pill_lossless)))
                if (n.leGameMode) {
                    LinkTelemetry.estimatedLatencyMs(n.lePriorityEnum)?.let { ms ->
                        add(LinkHeroPreference.Pill(getString(R.string.pill_latency_ms, ms)))
                    }
                }
            }
        }
        hero.update(
            LinkHeroPreference.Model(
                health = health,
                healthLabel = text.healthLabel(health),
                headline = headline,
                pills = pills,
            ),
        )

        if (q != null) {
            rssiRow.summary = text.ears(q.ears, { it.rssiDbm }) { it.toInt().toString() }?.let { getString(R.string.signal_dbm, it) } ?: noRssi
            bitrateRow.setTitle(R.string.signal_bitrate_le)
            bitrateRow.summary = kbps?.let {
                if (q.payloadBytes != null) getString(R.string.signal_kbps_payload, it, q.payloadBytes) else getString(R.string.kbps, it)
            } ?: "–"
            targetRow.setTitle(R.string.signal_target_le)
            targetRow.summary = targetKbps?.let { getString(R.string.kbps, it) } ?: "–"
            val qhsBase = formatLocalizedQhs(q.qhsLevel, n.leQuality.cappedFor(n.leLatency))
            qhsRow.summary = if (q.bn != null && qhsBase != "–") {
                getString(R.string.signal_qhs_with_bn, qhsBase, q.bn)
            } else {
                qhsBase
            }
            retransmitRow.summary = text.ears(q.ears, { it.retransmitPct }) { "%.1f".format(Locale.ROOT, it) }
                ?.let { getString(R.string.signal_percent, it) } ?: "–"
            val lostBase = text.ears(q.ears, { it.lostPerS }) { "%.1f".format(Locale.ROOT, it) }
                ?.let { getString(R.string.signal_lost_value, it, q.lostTotal) } ?: "–"
            val unackedLine = if (q.unackedTotal > 0L) {
                text.ears(q.ears, { it.unackedPerS }) { "%.1f".format(Locale.ROOT, it) }
                    ?.let { getString(R.string.signal_unacked_value, it, q.unackedTotal) }
                    ?: getString(R.string.signal_unacked_total, q.unackedTotal)
            } else {
                null
            }
            lostRow.summary = listOfNotNull(lostBase, unackedLine).joinToString("\n")
            asymLostRow.isVisible = q.lostAsymmetric
            if (q.lostAsymmetric) {
                asymLostRow.summary = if (q.lostImbalancePerS != null) {
                    getString(R.string.signal_asym_lost_summary, "%.1f".format(Locale.ROOT, q.lostImbalancePerS))
                } else {
                    getString(R.string.signal_asym_lost_summary_generic)
                }
            }
        } else {
            rssiRow.summary = link.rssiDbm?.let { getString(R.string.signal_dbm, it.toString()) } ?: noRssi
            bitrateRow.setTitle(R.string.signal_bitrate)
            bitrateRow.summary = kbps?.let { getString(R.string.kbps, it) } ?: "–"
            targetRow.setTitle(R.string.signal_target)
            targetRow.summary = targetKbps?.let { getString(R.string.kbps, it) } ?: "–"
            asymLostRow.isVisible = false
        }
        targetRow.isVisible = q == null || targetKbps != null
        qhsRow.isVisible = q != null
        retransmitRow.isVisible = q != null
        lostRow.isVisible = q != null
        wifiRow.isVisible = link.wifi24Ghz

        val history = n.link?.optJSONObject("history") ?: JSONObject()
        fun series(k: String) = history.optJSONArray(k).numbers()
        graph.update { g ->
            g.rssiTitle = getString(R.string.link_graph_rssi)
            g.bitrateTitle = getString(if (q != null) R.string.link_graph_bitrate_le else R.string.link_graph_bitrate)
            g.rssi = series("rssi_dbm")
            g.bitrate = series("bitrate_kbps")
            g.target = series("target_kbps")
            g.noRssi = noRssi
            g.lostTitle = getString(R.string.link_graph_lost)
            g.lost = if (q != null) series("lost_per_s") else emptyList()
        }
    }

    private fun formatLocalizedQhs(activeQhs: Int?, quality: dev.shizuka.galaxy.core.QleaQuality): String {
        val min = quality.minQhs
        val max = quality.maxQhs
        return when {
            activeQhs != null && quality.locked -> getString(R.string.signal_qhs_locked, activeQhs)
            activeQhs != null && min != null -> getString(R.string.signal_qhs_range, activeQhs, min, max)
            activeQhs != null -> getString(R.string.signal_qhs_auto, activeQhs, max)
            quality.locked -> getString(R.string.signal_qhs_cfg_locked, max)
            min != null -> getString(R.string.signal_qhs_cfg_range, min, max)
            else -> getString(R.string.signal_qhs_cfg_auto, max)
        }
    }
}
