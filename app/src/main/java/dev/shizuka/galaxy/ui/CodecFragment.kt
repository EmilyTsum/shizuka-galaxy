// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Intent
import android.provider.Settings
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.stringOrNull
import dev.shizuka.galaxy.ui.A2dpCodecs.ADAPTIVE
import dev.shizuka.galaxy.ui.A2dpCodecs.HQ
import dev.shizuka.galaxy.ui.A2dpCodecs.LL
import dev.shizuka.galaxy.ui.A2dpCodecs.LOSSLESS
import dev.shizuka.galaxy.ui.StatusHub.Busy

/**
 * The codec, one setting per row instead of every combination in one list.
 * - Connection: LE Audio or A2DP (only with aptX Adaptive LE; LE Audio alone has just LC3).
 * - A2DP: codec (aptX Adaptive / Lossless), mode (HQ / LL), sample rate, bit
 *   depth. Each pick is one codec switch, the other fields kept where the
 *   earbuds allow ([A2dpCodecs.change]); while it settles the rows wait.
 * - LE Audio: unified mode picker covering 48 kHz Lossless, 96 kHz HQ,
 *   aptX Low Latency (~29 ms), LC3 Low Latency (Game), and standard LC3,
 *   plus live negotiated playback & fallback diagnostics.
 */
internal class CodecFragment : ShizukaFragment() {
    private lateinit var text: StatusText
    private lateinit var connectionCategory: PreferenceCategory
    private lateinit var connectionRow: Preference

    private lateinit var a2dpCategory: PreferenceCategory
    private lateinit var switchingRow: Preference
    private lateinit var family: ChoicePreference
    private lateinit var mode: ChoicePreference
    private lateinit var rate: ChoicePreference
    private lateinit var bits: ChoicePreference
    private lateinit var noAptxRow: Preference
    private lateinit var a2dpFooter: FooterPreference

    private lateinit var leCategory: PreferenceCategory
    private lateinit var leMode: ChoicePreference
    private lateinit var lePlaying: Preference
    private lateinit var leFooter: FooterPreference

    private lateinit var emptyCategory: PreferenceCategory
    private lateinit var emptyRow: Preference

    /** The A2DP state the rows were drawn from, for the next pick. */
    private var offered: Map<String, A2dpCodecs.Caps> = emptyMap()
    private var current: A2dpCodecs.Setting? = null
    private var llSupported: Boolean = true
    private var llMaxRateHz: Int? = null

    override fun build() {
        text = StatusText(requireContext())

        connectionCategory = category(R.string.section_connection)
        connectionRow = row(connectionCategory, R.string.now_connection) { pickConnection() }.showsValue()

        a2dpCategory = category(R.string.section_codec_a2dp)
        switchingRow = row(a2dpCategory, R.string.codec_switching_title)
        family = choice(a2dpCategory, R.string.codec_family) { switchTo(A2dpCodecs.change(offered, current, family = it, allowLl = llSupported, llMaxRateHz = llMaxRateHz)) }
        mode = choice(a2dpCategory, R.string.codec_mode) { switchTo(A2dpCodecs.change(offered, current, mode = it, allowLl = llSupported, llMaxRateHz = llMaxRateHz)) }
        rate = choice(a2dpCategory, R.string.codec_rate) { switchTo(A2dpCodecs.change(offered, current, rate = it.toInt(), allowLl = llSupported, llMaxRateHz = llMaxRateHz)) }
        bits = choice(a2dpCategory, R.string.codec_bits) { switchTo(A2dpCodecs.change(offered, current, bits = it.toInt(), allowLl = llSupported, llMaxRateHz = llMaxRateHz)) }
        noAptxRow = link(a2dpCategory, R.string.codec_no_aptx_title, Screen.FEATURES)
        a2dpFooter = footer(R.string.codec_a2dp_footer)

        leCategory = category(R.string.section_codec_le)
        leMode = choice(leCategory, R.string.le_mode_title) { key ->
            if (Busy.LE_PRIORITY in busy) return@choice
            QleaPriority.parse(key)?.let { StatusHub.setLePriority(it) }
        }
        lePlaying = row(leCategory, R.string.codec_le_playing)
        leFooter = footer(R.string.codec_le_footer)

        emptyCategory = category()
        emptyRow = row(emptyCategory, R.string.codec_none_title) {
            if (now?.connected != true) runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            else SubActivity.open(requireContext(), Screen.FEATURES)
        }

        for (p in listOf(a2dpCategory, a2dpFooter, leCategory, leFooter, emptyCategory)) p.isVisible = false
    }

    override fun show(n: Now) {
        val ts = n.transportSwitchState
        val tsPending = ts?.isPending == true
        val tsFailed = ts?.isFailed == true
        val tsActive = ts?.isActive == true

        setSubtitle(n.name ?: ts?.name ?: ts?.address)
        connectionCategory.isVisible = n.running && n.qleaOn && (n.connected || tsActive)
        if (connectionCategory.isVisible) {
            connectionRow.isEnabled = !StatusHub.leBusy && !tsPending
            connectionRow.summary = when {
                Busy.LE_CONNECTION in busy || tsPending -> {
                    when (ts?.target) {
                        "le" -> getString(R.string.mode_switching_to, getString(R.string.connection_le))
                        "a2dp" -> getString(R.string.mode_switching_to, getString(R.string.connection_a2dp))
                        else -> getString(R.string.mode_switching)
                    }
                }
                tsFailed -> {
                    val err = ts?.error?.let { FeatureLabels.humanize(requireContext(), it) }
                    if (err != null) getString(R.string.transport_switch_failed, err)
                    else getString(R.string.transport_switch_failed_generic)
                }
                else -> getString(if (n.leDev != null) R.string.connection_le else R.string.connection_a2dp)
            }
        }
        val a2dp = n.dev != null
        val le = n.leDev != null && n.qleaOn
        a2dpCategory.isVisible = a2dp
        a2dpFooter.isVisible = a2dp
        leCategory.isVisible = le
        leFooter.isVisible = le
        emptyCategory.isVisible = !a2dp && !le && !tsActive
        when {
            a2dp -> showA2dp(n, n.dev!!)
            le -> showLe(n)
            tsActive -> Unit
            n.leDev != null -> {
                emptyRow.setTitle(R.string.codec_le_lc3_title)
                emptyRow.setSummary(R.string.codec_le_lc3_summary)
            }
            else -> {
                emptyRow.setTitle(R.string.codec_none_title)
                emptyRow.setSummary(R.string.codec_none_summary)
            }
        }
    }

    // --- A2DP ---

    private fun showA2dp(n: Now, dev: org.json.JSONObject) {
        val ctx = requireContext()
        llSupported = n.aptxLlSupported
        llMaxRateHz = n.aptxLlMaxRateHz
        offered = A2dpCodecs.offered(dev)
        current = A2dpCodecs.current(dev)
        val cur = current
        val sw = n.codecSwitch?.takeIf { it.stringOrNull("state") == "pending" }
        val settling = n.codecSettling
        val recovering = n.recovering
        val waiting = sw != null || settling || recovering || Busy.CODEC in busy
        switchingRow.isVisible = waiting
        switchingRow.setTitle(when {
            recovering -> R.string.codec_recovering_title
            settling && sw == null -> R.string.codec_settling_title
            else -> R.string.codec_switching_title
        })
        switchingRow.summary = when {
            recovering -> getString(R.string.codec_recovering_summary)
            sw != null -> A2dpCodecs.targetLabel(ctx, sw)
            settling -> getString(R.string.codec_settling_summary)
            else -> getString(R.string.mode_switching)
        }

        noAptxRow.isVisible = offered.isEmpty()
        val aptxPending = n.feature("aptx")?.optBoolean("pending_apply") == true
        noAptxRow.setSummary(when {
            n.phase("aptx") == "off" -> R.string.codec_no_aptx_feature
            aptxPending -> R.string.codec_no_aptx_pending
            else -> R.string.codec_no_aptx_earbuds
        })
        family.isVisible = offered.isNotEmpty()
        family.isEnabled = n.running && !waiting
        // Another codec (SBC, AAC…) shows by name until aptX is picked.
        val otherName = if (cur == null) CodecLabels.name(ctx, dev.optInt("codec_type", -1), dev.optLong("codec_specific1")) else null
        family.offer(offered.keys.map { it to A2dpCodecs.familyLabel(ctx, it) }, cur?.family,
            summary = otherName?.let { getString(R.string.codec_other, it) })

        val caps = cur?.let { offered[it.family] }
        mode.isVisible = cur?.family == ADAPTIVE
        rate.isVisible = caps != null
        bits.isVisible = caps != null
        a2dpFooter.setTitle(if (cur?.family == LOSSLESS) R.string.codec_a2dp_footer_lossless else R.string.codec_a2dp_footer)
        if (cur == null || caps == null) return
        val modes = if (llSupported) listOf(HQ, LL) else listOf(HQ)
        val recoverUnsupportedLl = cur.mode == LL && !llSupported
        // Keep a single fixed HQ choice disabled, but leave it actionable when an old
        // LL preference (which this build no longer supports) needs to be switched away from.
        mode.isEnabled = n.running && !waiting && (modes.size > 1 || recoverUnsupportedLl)
        mode.offer(
            modes.map { it to A2dpCodecs.modeLabel(ctx, it) },
            cur.mode,
            summary = if (recoverUnsupportedLl) getString(R.string.codec_mode_ll_unsupported) else null,
        )
        // A field with one value (Lossless is 44.1 kHz / 16 bit) shows it, greyed.
        rate.isEnabled = n.running && !waiting && caps.rates.size > 1
        rate.offer(caps.rates.map { it.toString() to A2dpCodecs.rateLabel(it) }, cur.rate.toString(),
            summary = A2dpCodecs.rateLabel(cur.rate))
        bits.isEnabled = n.running && !waiting && caps.bits.size > 1
        bits.offer(caps.bits.map { it.toString() to A2dpCodecs.bitsLabel(it) }, cur.bits.toString(),
            summary = A2dpCodecs.bitsLabel(cur.bits))
    }

    private fun switchTo(t: A2dpCodecs.Setting?) {
        if (t == null || t == current) return
        StatusHub.request(Busy.CODEC, "codec", t.family, t.mode, t.rate.toString(), t.bits.toString()) { null }
    }

    // --- LE Audio ---

    private fun showLe(n: Now) {
        val priority = n.lePriorityEnum
        StatusHub.rememberLeFormat(priority.key)
        val working = Busy.LE_PRIORITY in busy
        leMode.isEnabled = n.running && !StatusHub.leBusy
        val allModes = listOf(
            QleaPriority.LOSSLESS_48,
            QleaPriority.HQ_96,
            QleaPriority.LC3_LL,
            QleaPriority.LC3,
        )
        leMode.offer(
            allModes.map { it.key to text.leModeLabel(it) },
            priority.key,
            summary = if (working) getString(R.string.le_codec_working) else null,
        )
        // What plays may be a fallback from what was picked.
        lePlaying.isVisible = n.streaming
        val link = n.linkState?.takeIf { it.active }
        val q = link?.qlea
        val activeRate = q?.sampleRateHz
        val activeLossless = link?.lossless == true
        val fallbackNote = if (link == null) null else when {
            n.leUsesAptx && activeRate == null -> getString(R.string.codec_le_fallback_lc3)
            priority == QleaPriority.HQ_96 && activeRate != null && activeRate != 96000 ->
                getString(R.string.codec_le_fallback_rate, CodecLabels.khz(96000), CodecLabels.khz(activeRate))
            priority == QleaPriority.LOSSLESS_48 && activeRate != null && activeRate != 48000 ->
                getString(R.string.codec_le_fallback_rate, CodecLabels.khz(48000), CodecLabels.khz(activeRate))
            priority == QleaPriority.LOSSLESS_48 && activeRate == 48000 && !activeLossless ->
                getString(R.string.codec_le_fallback_lossy)
            !n.leUsesAptx && activeRate != null -> getString(R.string.codec_le_fallback_aptx)
            else -> null
        }
        lePlaying.summary = listOfNotNull(text.playing(n), fallbackNote).joinToString("\n")
    }

    // --- Connection ---

    private fun pickConnection() {
        val n = now?.takeIf { it.running && it.qleaOn } ?: return
        val address = n.address ?: n.transportSwitchState?.address ?: return
        val aptxActive = n.feature("aptx")?.let { it.stringOrNull("phase") != "off" && !it.optBoolean("pending_apply") } == true
        val options = listOf(
            Option("le", getString(R.string.connection_le), getString(R.string.connection_le_note)),
            Option("a2dp", getString(R.string.connection_a2dp), getString(
                if (aptxActive) R.string.connection_a2dp_note else R.string.connection_a2dp_stock_note)),
        )
        val currentMode = when {
            n.leDev != null -> "le"
            n.dev != null -> "a2dp"
            else -> n.transportSwitchState?.target
        }
        // Choosing LE Audio again repairs the policy, so the current entry can be picked too.
        pick(R.string.now_connection, options, currentMode, reselect = true) { mode ->
            StatusHub.switchTransport(mode, address)
        }
    }
}
