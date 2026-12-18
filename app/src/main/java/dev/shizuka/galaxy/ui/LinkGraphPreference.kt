// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.view.View
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import dev.shizuka.galaxy.R

/** A list row holding [LinkGraphView]; [update] redraws it with new history. */
class LinkGraphPreference(context: Context) : Preference(context) {
    private var view: LinkGraphView? = null
    private var apply: (LinkGraphView) -> Unit = {}
    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            if (view === v) view = null
        }
    }

    init {
        layoutResource = R.layout.pref_link_graph
        isSelectable = false
        isPersistent = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.isDividerAllowedAbove = false
        val next = holder.findViewById(R.id.link_graph) as LinkGraphView
        if (view !== next) {
            view?.removeOnAttachStateChangeListener(detachListener)
            view = next
            next.addOnAttachStateChangeListener(detachListener)
        }
        apply(next)
        next.relayoutIfNeeded()
        next.invalidate()
    }

    override fun onDetached() {
        view?.removeOnAttachStateChangeListener(detachListener)
        view = null
        super.onDetached()
    }

    fun update(block: (LinkGraphView) -> Unit) {
        apply = block
        view?.let { block(it); it.relayoutIfNeeded(); it.invalidate() }
    }
}
