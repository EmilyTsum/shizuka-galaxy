// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import dev.shizuka.galaxy.R

/** A list row holding [LinkGraphView]; [update] redraws it with new history. */
class LinkGraphPreference(context: Context) : Preference(context) {
    private var view: LinkGraphView? = null
    private var apply: (LinkGraphView) -> Unit = {}

    init {
        layoutResource = R.layout.pref_link_graph
        isSelectable = false
        isPersistent = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.isDividerAllowedAbove = false
        view = (holder.findViewById(R.id.link_graph) as LinkGraphView).also { apply(it); it.relayoutIfNeeded(); it.invalidate() }
    }

    fun update(block: (LinkGraphView) -> Unit) {
        apply = block
        view?.let { block(it); it.relayoutIfNeeded(); it.invalidate() }
    }
}
