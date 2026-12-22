// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import androidx.preference.SwitchPreferenceCompat
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.longOrNull
import dev.shizuka.galaxy.core.stringOrNull
import dev.shizuka.galaxy.ui.StatusHub.Busy
import org.json.JSONObject

/**
 * The features, grouped by what they change: A2DP, the Bluetooth controller,
 * LE Audio. A trial started here shows its keep/undo card at the top of this
 * screen too, and each switch says its state (trial time left, waiting to be
 * applied, why it cannot be turned on).
 */
internal class FeaturesFragment : ShizukaFragment() {
    private lateinit var notices: NoticeSection
    private val switches = mutableMapOf<String, SwitchPreferenceCompat>()

    private val groups = listOf(
        R.string.group_a2dp to listOf("aptx", "quality_lock"),
        R.string.group_controller to listOf("controller_fw", "qhs"),
        R.string.group_le to listOf("qlea"),
    )

    override fun build() {
        notices = NoticeSection(category(), problems = false)
        for ((title, keys) in groups) {
            val group = category(title)
            for (f in FeatureLabels.ALL.filter { it.key in keys }) {
                switches[f.key] = SwitchPreferenceCompat(preferenceManager.context).apply {
                    setTitle(f.title)
                    setSummary(f.summary)
                    isPersistent = false
                    isEnabled = false
                    setOnPreferenceChangeListener { _, value -> askToggle(f, value as Boolean); false }
                    group.addPreference(this)
                }
            }
        }
        footer(R.string.features_footer)
    }

    override fun show(n: Now) {
        notices.show(n)
        for (f in FeatureLabels.ALL) showFeature(f, n.feature(f.key), n.running)
    }

    private fun showFeature(f: FeatureLabels.Feature, x: JSONObject?, running: Boolean) {
        val sw = switches.getValue(f.key)
        val phase = x?.optString("phase") ?: "off"
        val available = x?.optBoolean("available") == true
        val working = Busy.feature(f.key) in busy
        val checked = phase != "off"
        val enabled = running && available && !working
        if (sw.isChecked != checked) sw.isChecked = checked
        if (sw.isEnabled != enabled) sw.isEnabled = enabled
        val nextSummary = when {
            working -> getString(R.string.feature_working)
            x == null -> getString(f.summary)
            phase == "trial" -> x.optLong("trial_remaining_s").let { getString(R.string.feature_trial_left, it / 60, it % 60) }
            !available -> unavailableText(x.optString("unsupported_reason"))
            x.optBoolean("pending_apply") -> getString(R.string.feature_pending)
            phase == "off" -> {
                // Why it went off by itself (failed, rolled back, crashed), with when.
                val note = x.stringOrNull("note")?.let { text ->
                    val t = FeatureLabels.humanize(requireContext(), text)
                    x.longOrNull("note_ms")?.takeIf { it > 0 }?.let { getString(R.string.feature_note, timeText(it), t) } ?: t
                }
                if (note != null) getString(f.summary) + "\n" + note else getString(f.summary)
            }
            else -> getString(f.summary)
        }
        if (sw.summary != nextSummary) sw.summary = nextSummary
    }

    /** Why a feature cannot be turned on: in the user's words where there is something to do, else the helper's. */
    private fun unavailableText(reason: String): String = when {
        "turn QHS or controller_fw on first" in reason -> getString(R.string.unavailable_needs_fw)
        reason.startsWith("already on with controller_fw") -> getString(R.string.unavailable_in_fw)
        "turn qhs off first" in reason -> getString(R.string.unavailable_qhs_on)
        reason == "the Bluetooth process is not running" -> getString(R.string.unavailable_bt_off)
        else -> getString(R.string.feature_unsupported, FeatureLabels.humanize(requireContext(), reason))
    }
}
