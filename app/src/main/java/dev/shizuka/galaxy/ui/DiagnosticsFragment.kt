// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.stringOrNull
import org.json.JSONObject

/**
 * The raw state for troubleshooting (design #10's "details"): the module and
 * helper, each feature's phase and payload, the Classic quality lock's
 * control values and graph check, and the hook's record in the audio HAL.
 * One row per value, and a row that copies all of it for a bug report.
 */
internal class DiagnosticsFragment : ShizukaFragment() {
    private class Section(val category: PreferenceCategory) {
        val rows = linkedMapOf<String, Preference>()
    }

    private lateinit var module: Section
    private lateinit var features: Section
    private lateinit var lock: Section
    private lateinit var hook: Section

    override fun build() {
        module = Section(category(R.string.diag_module))
        features = Section(category(R.string.diag_features))
        lock = Section(category(R.string.diag_lock))
        hook = Section(category(R.string.diag_hook))
        row(category(), R.string.diag_copy) {
            val text = listOf(module, features, lock, hook).joinToString("\n\n") { s ->
                "[${s.category.title}]\n" + s.rows.entries.filter { it.value.isVisible }.joinToString("\n") { "${it.key}: ${it.value.summary}" }
            }
            val cm = requireContext().getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("Shizuka", text))
            Toasts.show(requireContext(), R.string.diag_copied)
        }
    }

    override fun showUnreachable() {
        fill(module, listOf("app" to BuildConfig.VERSION_NAME, "module" to getString(R.string.status_no_root_short)))
    }

    override fun show(n: Now) {
        val h = n.h
        fill(module, listOfNotNull(
            "app" to BuildConfig.VERSION_NAME,
            "module" to (n.moduleVersion ?: getString(R.string.status_not_installed)),
            n.moduleBuild?.let { "module_build" to it },
            "helper" to if (n.running) "running" else "stopped",
            h?.stringOrNull("profile")?.let { "profile" to it },
            h?.opt("hal_pid")?.let { "hal_pid" to it.toString() },
        ))
        fill(features, FeatureLabels.ALL.mapNotNull { f ->
            n.feature(f.key)?.let { x -> f.key to (x.optString("phase") + (x.stringOrNull("payload")?.let { " · $it" } ?: "")) }
        })
        fill(lock, h?.optJSONObject("quality_lock")?.let { q -> q.keys().asSequence().map { it to shown(q.opt(it)) }.toList() }.orEmpty())
        fill(hook, h?.optJSONObject("hal_hook")?.let { k -> k.keys().asSequence().sorted().map { it to shown(k.opt(it)) }.toList() }.orEmpty())
    }

    /** A JSON value as text; a missing one as a dash rather than "null". */
    private fun shown(v: Any?) = if (v == null || v == JSONObject.NULL) "–" else v.toString()

    /** Shows [values] in [s], adding rows as new keys appear and hiding the ones gone. */
    private fun fill(s: Section, values: List<Pair<String, String>>) {
        val keys = HashSet<String>(values.size * 2)
        for ((key, value) in values) {
            keys.add(key)
            val row = s.rows.getOrPut(key) {
                Preference(preferenceManager.context).apply {
                    title = key
                    isPersistent = false
                    s.category.addPreference(this)
                }
            }
            if (row.summary != value) row.summary = value
            if (!row.isVisible) row.isVisible = true
        }
        s.rows.forEach { (key, row) -> if (key !in keys && row.isVisible) row.isVisible = false }
        val nonEmpty = values.isNotEmpty()
        if (s.category.isVisible != nonEmpty) s.category.isVisible = nonEmpty
    }
}
