// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import dev.shizuka.galaxy.R

/** The features as the app shows them, in screen order, and their names in the helper's messages. */
internal object FeatureLabels {
    class Feature(val key: String, val title: Int, val summary: Int)

    /** Classic first (aptX, then what tunes it), then the controller, then LE Audio. */
    val ALL = listOf(
        Feature("aptx", R.string.feature_aptx, R.string.feature_aptx_summary),
        Feature("quality_lock", R.string.feature_quality_lock, R.string.feature_quality_lock_summary),
        Feature("controller_fw", R.string.feature_controller_fw, R.string.feature_controller_fw_summary),
        Feature("qhs", R.string.feature_qhs, R.string.feature_qhs_summary),
        Feature("qlea", R.string.feature_qlea, R.string.feature_qlea_summary),
    )

    fun title(context: Context, key: String): String =
        ALL.firstOrNull { it.key == key }?.let { context.getString(it.title) } ?: key

    private val KEY = Regex("(?<![\\w/])(${ALL.joinToString("|") { it.key }})(?![\\w/])")

    /** The helper's English message with feature keys ("controller_fw") replaced by their names. */
    fun humanize(context: Context, text: String): String = humanize(text) { title(context, it) }

    internal fun humanize(text: String, title: (String) -> String): String = text.replace(KEY) { title(it.value) }
}
