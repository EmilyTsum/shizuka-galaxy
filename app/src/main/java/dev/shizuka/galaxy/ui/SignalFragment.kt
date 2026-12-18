// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.booleanOrNull
import dev.shizuka.galaxy.core.intOrNull
import dev.shizuka.galaxy.core.longOrNull
import dev.shizuka.galaxy.core.numbers
import java.util.Locale
import org.json.JSONObject

/**
 * The link while streaming: each value on its own row (RSSI, bitrate, and
 * over A2DP the encoder's target, over aptX Adaptive LE retransmits and
 * losses per earbud), then the last 20 seconds as 10 Hz graphs.
 */
internal class SignalFragment : ShizukaFragment() {
    override val highRefreshRate: Boolean get() = true
    private lateinit var text: StatusText
    private lateinit var nowCategory: PreferenceCategory
    private lateinit var rssiRow: Preference
    private lateinit var bitrateRow: Preference
    private lateinit var targetRow: Preference
    private lateinit var retransmitRow: Preference
    private lateinit var lostRow: Preference
    private lateinit var wifiRow: Preference
    private lateinit var graphCategory: PreferenceCategory
    private lateinit var graph: LinkGraphPreference
    private lateinit var idleCategory: PreferenceCategory
    private lateinit var idleRow: Preference

    override fun build() {
        text = StatusText(requireContext())
        nowCategory = category(R.string.section_signal_now)
        rssiRow = row(nowCategory, R.string.signal_rssi)
        bitrateRow = row(nowCategory, R.string.signal_bitrate)
        targetRow = row(nowCategory, R.string.signal_target)
        retransmitRow = row(nowCategory, R.string.signal_retransmit)
        lostRow = row(nowCategory, R.string.signal_lost)
        wifiRow = row(nowCategory, R.string.signal_wifi_title).apply { setSummary(R.string.signal_wifi_summary) }
        graphCategory = category(R.string.section_signal_graph)
        graph = LinkGraphPreference(preferenceManager.context).also { graphCategory.addPreference(it) }
        idleCategory = category()
        idleRow = row(idleCategory, R.string.signal_idle_title)
        for (p in listOf(nowCategory, graphCategory)) p.isVisible = false
    }

    override fun show(n: Now) {
        setSubtitle(n.name)
        val link = n.link?.takeIf { n.running && n.connected && n.streaming }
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
        val q = link.optJSONObject("qlea")
        val noRssi = getString(if (n.lockHeld > 0) R.string.link_no_rssi_locked else R.string.link_no_rssi)
        val kbps = link.longOrNull("bitrate_bps")?.let { it / 1000 }
        if (q != null) {
            rssiRow.summary = text.ears(q, "rssi_dbm") { it.toInt().toString() }?.let { getString(R.string.signal_dbm, it) } ?: noRssi
            val payload = q.intOrNull("payload_bytes")
            bitrateRow.summary = kbps?.let {
                if (payload != null) getString(R.string.signal_kbps_payload, it, payload) else getString(R.string.kbps, it)
            } ?: "–"
            retransmitRow.summary = text.ears(q, "retransmit_pct") { "%.1f".format(Locale.ROOT, it) }?.let { getString(R.string.signal_percent, it) } ?: "–"
            lostRow.summary = text.ears(q, "lost_per_s") { "%.1f".format(Locale.ROOT, it) }
                ?.let { getString(R.string.signal_lost_value, it, q.optLong("lost_total")) } ?: "–"
        } else {
            rssiRow.summary = link.intOrNull("rssi_dbm")?.let { getString(R.string.signal_dbm, it.toString()) } ?: noRssi
            bitrateRow.summary = kbps?.let { getString(R.string.kbps, it) } ?: "–"
            targetRow.summary = link.longOrNull("target_bps")?.let { getString(R.string.kbps, it / 1000) } ?: "–"
        }
        // The encoder's target is A2DP's; retransmits and losses come from the LE controller's reports.
        targetRow.isVisible = q == null
        retransmitRow.isVisible = q != null
        lostRow.isVisible = q != null
        wifiRow.isVisible = link.booleanOrNull("wifi_24ghz") == true

        val history = link.optJSONObject("history") ?: JSONObject()
        fun series(k: String) = history.optJSONArray(k).numbers()
        graph.update { g ->
            g.rssiTitle = getString(R.string.link_graph_rssi)
            // Only the A2DP encoder has a target (the dashed line).
            g.bitrateTitle = getString(if (q != null) R.string.link_graph_bitrate_le else R.string.link_graph_bitrate)
            g.rssi = series("rssi_dbm")
            g.bitrate = series("bitrate_kbps")
            g.target = series("target_kbps")
            g.noRssi = noRssi
            g.lostTitle = getString(R.string.link_graph_lost)
            g.lost = if (q != null) series("lost_per_s") else emptyList()
        }
    }
}
