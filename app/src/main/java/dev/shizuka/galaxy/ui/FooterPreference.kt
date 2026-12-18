// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.util.TypedValue
import android.widget.TextView
import androidx.preference.PreferenceViewHolder
import dev.oneuiproject.oneui.preference.DescriptionPreference

/**
 * Explanatory text between the cards, under the section it explains. One UI's
 * description row, but in the secondary text colour and a size smaller, so it
 * reads as a note and not as another setting.
 */
class FooterPreference(context: Context) : DescriptionPreference(context) {
    init {
        isPersistent = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        (holder.findViewById(dev.oneuiproject.oneui.design.R.id.title) as? TextView)?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(context.themeColor(android.R.attr.textColorSecondary))
        }
    }
}
