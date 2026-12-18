// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.content.res.ColorStateList
import androidx.preference.DropDownPreference

/**
 * One setting with a few values, picked from One UI's pop-up list anchored to
 * the row (no dialog), with the current value under the title in the accent
 * colour. The value is never changed by the pick itself: [onPick] asks the
 * helper, and the next status frame sets it through [offer]. A pick that
 * fails leaves the row where it was.
 */
class ChoicePreference(context: Context, private val onPick: (String) -> Unit) : DropDownPreference(context) {
    init {
        isPersistent = false
        seslSetSummaryColor(valueColors(context))
        setOnPreferenceChangeListener { _, value ->
            val picked = value as String
            onPick(picked)
            if (picked != this.value) notifyChanged() // puts the pop-up's check back on the real value
            false
        }
    }

    /** Shows [choices] (value to label) with [value] checked; [summary] overrides the label shown. */
    fun offer(choices: List<Pair<String, CharSequence>>, value: String?, summary: CharSequence? = null) {
        val curEntries = entries
        val curValues = entryValues
        var changed = curEntries == null || curValues == null || curEntries.size != choices.size || curValues.size != choices.size
        if (!changed) {
            for (i in choices.indices) {
                if (curEntries!![i] != choices[i].second || curValues!![i].toString() != choices[i].first) {
                    changed = true
                    break
                }
            }
        }
        if (changed) {
            entries = Array(choices.size) { choices[it].second }
            entryValues = Array<CharSequence>(choices.size) { choices[it].first }
        }
        if (value != null && value != this.value) this.value = value
        val nextSummary = summary ?: choices.firstOrNull { it.first == value }?.second
        if (this.summary != nextSummary) this.summary = nextSummary
    }

    companion object {
        /** The accent colour, dimmed while the row is disabled. */
        fun valueColors(context: Context): ColorStateList {
            val accent = context.getColor(dev.shizuka.galaxy.R.color.accent)
            return ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf((accent and 0x00FFFFFF) or 0x66000000, accent),
            )
        }
    }
}
