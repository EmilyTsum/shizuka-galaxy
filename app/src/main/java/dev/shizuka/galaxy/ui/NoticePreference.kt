// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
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
 *
 * Unlike One UI's TipsCardPreference, the buttons are rebuilt on every bind,
 * so they survive the list recycling the row and can be disabled while busy.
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
            if (error) ctx.getColor(R.color.notice_error) else themeColor(ctx, android.R.attr.textColorPrimary))
        val bar = holder.findViewById(R.id.notice_buttons) as LinearLayout
        bar.removeAllViews()
        for (b in buttons) {
            bar.addView(TextView(ctx, null, 0, R.style.NoticeButton).apply {
                text = b.label
                isEnabled = buttonsEnabled
                alpha = if (buttonsEnabled) 1f else 0.4f
                if (b.primary) setTextColor(ctx.getColor(R.color.accent))
                setOnClickListener { if (buttonsEnabled) b.onClick() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        bar.visibility = if (buttons.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        holder.findViewById(R.id.notice_no_buttons).visibility =
            if (buttons.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun themeColor(ctx: Context, attr: Int): Int {
        val tv = android.util.TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return if (tv.resourceId != 0) ctx.getColor(tv.resourceId) else tv.data
    }
}
