// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import dev.shizuka.galaxy.R

/**
 * Compact One UI hero card at the top of the Signal screen: a color-coded
 * [LinkHealth] status pill, headline bitrate/codec readout, and a row of
 * compact telemetry pills (QHS, BN, FT/latency, PDU, unacked).
 */
internal class LinkHeroPreference(context: Context) : Preference(context) {
    data class Pill(val text: String, val warn: Boolean = false)

    data class Model(
        val health: LinkHealth,
        val healthLabel: String,
        val headline: String,
        val pills: List<Pill>,
    )

    private var model: Model? = null

    init {
        layoutResource = R.layout.pref_link_hero
        isSelectable = false
        isPersistent = false
    }

    fun update(next: Model) {
        if (model == next) return
        model = next
        notifyChanged()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.isDividerAllowedAbove = false
        val m = model ?: return
        val ctx = holder.itemView.context

        val healthView = holder.findViewById(R.id.hero_health_pill) as TextView
        val (fgColor, bgColor) = when (m.health) {
            LinkHealth.GOOD -> ctx.getColor(R.color.link_good) to ctx.getColor(R.color.link_good_bg)
            LinkHealth.DEGRADED -> ctx.getColor(R.color.link_warn) to ctx.getColor(R.color.link_warn_bg)
            LinkHealth.POOR -> ctx.getColor(R.color.link_bad) to ctx.getColor(R.color.link_bad_bg)
        }
        healthView.text = m.healthLabel
        healthView.setTextColor(fgColor)
        healthView.backgroundTintList = ColorStateList.valueOf(bgColor)

        val headlineView = holder.findViewById(R.id.hero_headline) as TextView
        headlineView.text = m.headline

        val strip = holder.findViewById(R.id.hero_pills) as LinearLayout
        val scroll = holder.findViewById(R.id.hero_pills_scroll)
        scroll.visibility = if (m.pills.isEmpty()) View.GONE else View.VISIBLE
        if (strip.tag == m.pills) return

        strip.removeAllViews()
        val density = ctx.resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val padV = (4 * density).toInt()
        val gap = (6 * density).toInt()
        val neutralFg = ctx.themeColor(android.R.attr.textColorPrimary)
        val neutralBg = ctx.getColor(R.color.pill_neutral_bg)
        val warnFg = ctx.getColor(R.color.link_warn)
        val warnBg = ctx.getColor(R.color.link_warn_bg)
        val pillTypeface = Typeface.create("sec", Typeface.NORMAL)

        m.pills.forEachIndexed { idx, pill ->
            val tv = TextView(ctx).apply {
                text = pill.text
                textSize = 12f
                typeface = pillTypeface
                setPadding(padH, padV, padH, padV)
                setBackgroundResource(R.drawable.bg_status_pill)
                setTextColor(if (pill.warn) warnFg else neutralFg)
                backgroundTintList = ColorStateList.valueOf(if (pill.warn) warnBg else neutralBg)
                isSingleLine = true
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (idx > 0) marginStart = gap
            }
            strip.addView(tv, lp)
        }
        strip.tag = m.pills
    }
}
