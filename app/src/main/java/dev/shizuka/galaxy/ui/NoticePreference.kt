// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import dev.shizuka.galaxy.R

/**
 * A card at the top of the screen for something that needs the user now:
 * a trial to keep or undo, features waiting to be applied, or why nothing
 * works. Its buttons act at once, without another dialog.
 */
class NoticePreference(context: Context) : Preference(context) {
    /** [primary] is drawn in the accent colour: the step the notice suggests. */
    class Button(val label: CharSequence, val primary: Boolean = false, val onClick: () -> Unit)

    var buttons: List<Button> = emptyList()
        set(value) { field = value; notifyChanged() }

    var buttonsEnabled = true
        set(value) { if (field != value) { field = value; notifyChanged() } }

    /** Something is wrong (no root, helper stopped): the title is red. */
    var error = false
        set(value) { if (field != value) { field = value; notifyChanged() } }

    init {
        layoutResource = R.layout.pref_notice
        isSelectable = false
        isPersistent = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val ctx = holder.itemView.context
        (holder.findViewById(android.R.id.title) as TextView).setTextColor(
            if (error) ctx.getColor(R.color.notice_error) else ctx.themeColor(android.R.attr.textColorPrimary))
        val bar = holder.findViewById(R.id.notice_buttons) as LinearLayout
        val sig = buttons.map { it.label.toString() to it.primary }
        val reuse = bar.childCount == buttons.size && bar.tag == sig
        val targetAlpha = if (buttonsEnabled) 1f else 0.4f
        if (reuse) {
            for (i in buttons.indices) {
                val b = buttons[i]
                (bar.getChildAt(i) as TextView).apply {
                    isEnabled = buttonsEnabled
                    alpha = targetAlpha
                    setOnClickListener { if (buttonsEnabled) b.onClick() }
                }
            }
        } else {
            bar.removeAllViews()
            for (b in buttons) {
                bar.addView(TextView(ctx, null, 0, R.style.NoticeButton).apply {
                    text = b.label
                    isEnabled = buttonsEnabled
                    alpha = targetAlpha
                    if (b.primary) setTextColor(ctx.getColor(R.color.accent))
                    setOnClickListener { if (buttonsEnabled) b.onClick() }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            bar.tag = sig
        }
        bar.visibility = if (buttons.isEmpty()) View.GONE else View.VISIBLE
        holder.findViewById(R.id.notice_no_buttons).visibility =
            if (buttons.isEmpty()) View.VISIBLE else View.GONE
    }
}
