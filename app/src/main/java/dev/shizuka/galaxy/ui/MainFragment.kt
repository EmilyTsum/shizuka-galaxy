// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import dev.shizuka.galaxy.R
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * The main screen (design #10): what is playing and whether the quality lock
 * really took effect, the features with their trials, and the lock levels of
 * the active earbuds. Everything goes through the `shizuka` CLI as root
 * ([RootShell]); the screen polls it while visible.
 */
class MainFragment : PreferenceFragmentCompat() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val poll = Runnable { refresh() }

    private lateinit var device: Preference
    private lateinit var mode: Preference
    private lateinit var lock: Preference
    private lateinit var helper: Preference
    private lateinit var featureCategory: PreferenceCategory
    private lateinit var levelCategory: PreferenceCategory
    private val switches = mutableMapOf<String, SwitchPreferenceCompat>()
    private val trialRows = mutableMapOf<String, Preference>()
    private val levels = mutableMapOf<String, SeekBarPreference>()

    /** Features with a request in flight; their switches stay disabled. */
    private val busy = mutableSetOf<String>()
    private var lockAddress: String? = null
    private var lockSettings = JSONObject()
    private var lastHelperStatus: JSONObject? = null
    private var lastDevice: JSONObject? = null

    /** A codec and format the picker offers; [family]/[codecMode] are the CLI's words. */
    private data class Choice(val label: String, val family: String, val codecMode: String, val rate: Int, val bits: Int)

    private data class Feature(val key: String, val title: Int, val summary: Int)

    private val featureList = listOf(
        Feature("quality_lock", R.string.feature_quality_lock, R.string.feature_quality_lock_summary),
        Feature("aptx", R.string.feature_aptx, R.string.feature_aptx_summary),
        Feature("qhs", R.string.feature_qhs, R.string.feature_qhs_summary),
    )
    private val modes = listOf(
        "hq96" to R.string.level_hq96,
        "hq48" to R.string.level_hq48,
        "lossless" to R.string.level_lossless,
    )

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = preferenceManager.context
        val screen = preferenceManager.createPreferenceScreen(ctx)
        preferenceScreen = screen

        val now = category(R.string.section_now)
        device = row(now, R.string.now_device)
        mode = row(now, R.string.now_mode).apply {
            isVisible = false
            setOnPreferenceClickListener { pickMode(); true }
        }
        lock = row(now, R.string.now_lock).apply { setOnPreferenceClickListener { showDetails(); true } }
        helper = row(now, R.string.now_helper)

        featureCategory = category(R.string.section_features)
        for (f in featureList) {
            val sw = SwitchPreferenceCompat(ctx).apply {
                key = "feature_${f.key}"
                setTitle(f.title)
                setSummary(f.summary)
                isPersistent = false
                isEnabled = false
                setOnPreferenceChangeListener { _, value -> askToggle(f, value as Boolean); false }
            }
            featureCategory.addPreference(sw)
            switches[f.key] = sw
            val trial = Preference(ctx).apply {
                key = "trial_${f.key}"
                isPersistent = false
                isVisible = false
                setOnPreferenceClickListener { askTrial(f); true }
            }
            featureCategory.addPreference(trial)
            trialRows[f.key] = trial
        }

        levelCategory = category(R.string.section_levels)
        for ((mode, title) in modes) {
            val bar = SeekBarPreference(ctx).apply {
                key = "level_$mode"
                setTitle(title)
                isPersistent = false
                min = 0
                max = 5
                showSeekBarValue = false
                updatesContinuously = false
                setOnPreferenceChangeListener { p, value -> setLevel(mode, p as SeekBarPreference, value as Int); true }
            }
            levelCategory.addPreference(bar)
            levels[mode] = bar
        }
        levelCategory.addPreference(Preference(ctx).apply {
            isSelectable = false
            isPersistent = false
            setSummary(R.string.levels_footer)
        })
        levelCategory.isVisible = false
    }

    private fun category(title: Int) = PreferenceCategory(preferenceManager.context).apply {
        setTitle(title)
        isPersistent = false
        preferenceScreen.addPreference(this)
    }

    // Selectable: One UI greys out rows that are not.
    private fun row(parent: PreferenceCategory, title: Int) = Preference(preferenceManager.context).apply {
        setTitle(title)
        isPersistent = false
        parent.addPreference(this)
    }

    override fun onResume() {
        super.onResume()
        refresh(withLevels = true)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(poll)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun refresh(withLevels: Boolean = false) {
        main.removeCallbacks(poll)
        io.execute {
            val status = runCatching { RootShell.shizukaJson("status") }
            val settings = if (withLevels || lockSettings.length() == 0) runCatching { RootShell.shizukaJson("lock") }.getOrNull() else null
            main.post {
                if (!isAdded) return@post
                settings?.let { lockSettings = it.optJSONObject("quality_lock") ?: JSONObject() }
                status.fold(::show, { showNoRoot() })
                if (isResumed) main.postDelayed(poll, POLL_MS)
            }
        }
    }

    private fun showNoRoot() {
        (activity as? MainActivity)?.setSubtitle(getString(R.string.status_no_root_short))
        device.summary = getString(R.string.status_no_root)
        lock.summary = null
        helper.summary = null
        switches.values.forEach { it.isEnabled = false }
        levelCategory.isVisible = false
    }

    private fun show(s: JSONObject) {
        val h = s.optJSONObject("helper_status")
        lastHelperStatus = h
        val running = s.optBoolean("helper_running")
        val version = s.optString("module_version").ifEmpty { getString(R.string.status_not_installed) }
        helper.summary = getString(if (running) R.string.helper_running else R.string.helper_stopped, version) +
            if (s.optBoolean("old_module_present")) "\n" + getString(R.string.status_old_module) else ""

        val dev = h?.optJSONObject("device")
        val codec = dev?.let { codecText(it) }
        device.title = dev?.optString("name")?.ifEmpty { null } ?: getString(R.string.now_device)
        device.summary = codec ?: getString(R.string.now_no_device)
        lastDevice = dev
        val choices = dev?.let { choices(it) }.orEmpty()
        mode.isVisible = choices.isNotEmpty() && running
        mode.summary = choices.firstOrNull { isCurrent(it, dev!!) }?.label ?: getString(R.string.mode_other)
        (activity as? MainActivity)?.setSubtitle(
            if (!running) getString(R.string.helper_stopped_short) else codec ?: getString(R.string.now_no_device))

        val features = h?.optJSONObject("features")
        lock.summary = lockText(h, features?.optJSONObject("quality_lock"))
        for (f in featureList) showFeature(f, features?.optJSONObject(f.key), running)

        // Levels: for the active earbuds, once the quality lock can be used.
        val address = dev?.optString("address")?.ifEmpty { null }
        val lockUsable = features?.optJSONObject("quality_lock")?.optBoolean("available") == true
        levelCategory.isVisible = address != null && lockUsable
        if (address != null) {
            levelCategory.title = getString(R.string.section_levels_for, dev.optString("name").ifEmpty { address })
            if (address != lockAddress) {
                lockAddress = address
                val saved = lockSettings.optJSONObject(address.uppercase())
                for ((mode, _) in modes) levels[mode]?.let { bar ->
                    bar.value = saved?.optInt(mode, 0) ?: 0
                    bar.summary = levelText(bar.value)
                }
            }
        }
    }

    private fun showFeature(f: Feature, x: JSONObject?, running: Boolean) {
        val sw = switches.getValue(f.key)
        val trial = trialRows.getValue(f.key)
        val phase = x?.optString("phase") ?: "off"
        val available = x?.optBoolean("available") == true
        sw.isChecked = phase != "off"
        sw.isEnabled = running && available && f.key !in busy
        sw.summary = when {
            f.key in busy -> getString(R.string.feature_working)
            x == null -> getString(f.summary)
            !available -> getString(R.string.feature_unsupported, x.optString("unsupported_reason"))
            phase == "off" && !x.isNull("note") && x.optString("note").startsWith("rolled back") ->
                getString(f.summary) + "\n" + x.optString("note")
            phase == "off" && !x.isNull("note") && x.optString("note").startsWith("failed") ->
                getString(f.summary) + "\n" + x.optString("note")
            x.optBoolean("pending_after_boot") -> getString(R.string.feature_pending)
            else -> getString(f.summary)
        }
        trial.isVisible = phase == "trial"
        if (phase == "trial") {
            val left = x!!.optLong("trial_remaining_s")
            trial.title = getString(R.string.trial_row_title, getString(f.title))
            trial.summary = getString(R.string.trial_row_summary, left / 60, left % 60)
        }
    }

    private fun codecText(dev: JSONObject): String {
        val type = dev.optInt("codec_type", -1)
        val name = when (type) {
            0 -> "SBC"; 1 -> "AAC"; 2 -> "aptX"; 3 -> "aptX HD"; 4 -> "LDAC"; 5 -> "LC3"; 6 -> "Opus"
            7 -> when (dev.optLong("codec_specific1")) {
                4096L -> "aptX Adaptive HQ"
                8192L -> "aptX Adaptive LL"
                else -> "aptX Adaptive"
            }
            12 -> "aptX Lossless"; 13 -> "aptX Low Latency"
            else -> getString(R.string.codec_unknown, type)
        }
        val rate = dev.optInt("sample_rate_hz")
        val khz = if (rate % 1000 == 0) "${rate / 1000}" else "%.1f".format(rate / 1000.0)
        return "$name · $khz kHz / ${dev.optInt("bits_per_sample")} bit"
    }

    /** Whether the lock really holds now, not just what is set (design #10). */
    private fun lockText(h: JSONObject?, feature: JSONObject?): String {
        if (h == null) return getString(R.string.lock_unknown)
        if (feature?.optString("phase") == "off") return getString(R.string.lock_feature_off)
        val q = h.optJSONObject("quality_lock") ?: return getString(R.string.lock_unknown)
        val mode = q.opt("mode") as? String ?: return getString(R.string.lock_not_lockable)
        val level = q.optInt("level")
        if (level == 0) return getString(R.string.lock_off_for_mode, modeName(mode))
        val hook = h.optJSONObject("hal_hook") ?: return getString(R.string.lock_no_hook, level)
        val state = when (q.optString("graph")) {
            "ok" -> getString(R.string.lock_applied, level)
            "none" -> getString(R.string.lock_waiting, level)
            "init_failed" -> getString(R.string.lock_failed, level, hook.optString("last_result"))
            else -> getString(R.string.lock_reopening, level)
        }
        return state + "\n" + getString(R.string.lock_counts,
            hook.optLong("applied"), hook.optLong("rate_mismatch"), q.optInt("restarts"))
    }

    private fun modeName(mode: String) = getString(when (mode) {
        "hq96" -> R.string.level_hq96
        "hq48" -> R.string.level_hq48
        else -> R.string.level_lossless
    })

    private fun levelText(level: Int) =
        if (level == 0) getString(R.string.level_off) else getString(R.string.level_n, level)

    private fun setLevel(mode: String, bar: SeekBarPreference, level: Int) {
        val address = lockAddress ?: return
        bar.summary = levelText(level)
        io.execute {
            val ok = runCatching { RootShell.shizukaJson("lock", address, mode, level.toString()) }.isSuccess
            runCatching { RootShell.shizukaJson("lock") }.getOrNull()?.let { s ->
                main.post { lockSettings = s.optJSONObject("quality_lock") ?: JSONObject() }
            }
            if (!ok) main.post { if (isAdded) Toasts.show(requireContext(), R.string.level_failed) }
        }
    }

    private fun khz(rate: Int) = if (rate % 1000 == 0) "${rate / 1000}" else "%.1f".format(rate / 1000.0)

    /** aptX Lossless, and aptX Adaptive HQ and LL at each rate, as far as the earbuds offer them. */
    private fun choices(dev: JSONObject): List<Choice> {
        val list = dev.optJSONArray("choices") ?: return emptyList()
        val out = mutableListOf<Choice>()
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            val rates = c.optJSONArray("sample_rates_hz")?.let { a -> List(a.length()) { a.getInt(it) } }.orEmpty()
            val bits = c.optJSONArray("bits_per_sample")?.let { a -> List(a.length()) { a.getInt(it) } }.orEmpty()
            val b = bits.maxOrNull() ?: continue
            when (c.optString("family")) {
                "lossless" -> if (44100 in rates && 16 in bits) out += Choice(
                    getString(R.string.mode_lossless, "44.1", 16), "lossless", "hq", 44100, 16)
                "adaptive" -> {
                    val sorted = rates.sortedDescending()
                    for (r in sorted) out += Choice(getString(R.string.mode_hq, khz(r), b), "adaptive", "hq", r, b)
                    // LL is not limited to 48 kHz: on SM-S931Z the DSP took LL at 44.1 and 96 kHz too.
                    for (r in sorted) out += Choice(getString(R.string.mode_ll, khz(r), b), "adaptive", "ll", r, b)
                }
            }
        }
        return out
    }

    private fun isCurrent(c: Choice, dev: JSONObject): Boolean {
        val type = dev.optInt("codec_type")
        val sameFormat = dev.optInt("sample_rate_hz") == c.rate && dev.optInt("bits_per_sample") == c.bits
        return sameFormat && when (c.family) {
            "lossless" -> type == 12
            else -> type == 7 && dev.optLong("codec_specific1") == if (c.codecMode == "ll") 8192L else 4096L
        }
    }

    private fun pickMode() {
        val dev = lastDevice ?: return
        val list = choices(dev)
        if (list.isEmpty()) return
        val current = list.indexOfFirst { isCurrent(it, dev) }
        var dialog: AlertDialog? = null
        dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.now_mode)
            .setSingleChoiceItems(list.map { it.label }.toTypedArray(), current) { _, which ->
                dialog?.dismiss()
                if (which == current) return@setSingleChoiceItems
                val c = list[which]
                mode.summary = getString(R.string.mode_switching)
                io.execute {
                    val answer = runCatching { RootShell.shizukaJson("codec", c.family, c.codecMode, c.rate.toString(), c.bits.toString()) }
                    main.post {
                        if (!isAdded) return@post
                        answer.exceptionOrNull()?.let { Toasts.show(requireContext(), it.message ?: it.toString()) }
                        main.postDelayed({ if (isResumed) refresh() }, 1500)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** The raw lock state: control file values, graph check and the hook's record in the HAL. */
    private fun showDetails() {
        val h = lastHelperStatus ?: return
        val text = buildString {
            h.optJSONObject("quality_lock")?.let { q -> q.keys().forEach { appendLine("$it: ${q.opt(it)}") } }
            appendLine("hal_pid: ${h.opt("hal_pid")}")
            h.optJSONObject("hal_hook")?.let { k -> k.keys().asSequence().sorted().forEach { appendLine("hook.$it: ${k.opt(it)}") } }
        }.trimEnd()
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.lock_details)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun askToggle(f: Feature, on: Boolean) {
        AlertDialog.Builder(requireContext())
            .setTitle(getString(if (on) R.string.toggle_on_title else R.string.toggle_off_title, getString(f.title)))
            .setMessage(if (on) R.string.toggle_on_message else R.string.toggle_off_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (on) R.string.toggle_on else R.string.toggle_off) { _, _ ->
                run(f, "feature", f.key, if (on) "on" else "off")
            }
            .show()
    }

    private fun askTrial(f: Feature) {
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.trial_title, getString(f.title)))
            .setMessage(R.string.trial_text)
            .setNeutralButton(R.string.trial_rollback) { _, _ -> run(f, "trial", "rollback", f.key) }
            .setPositiveButton(R.string.trial_confirm) { _, _ -> run(f, "trial", "confirm", f.key) }
            .show()
    }

    /** Runs a CLI request that may take a while (restarts Bluetooth), then shows its answer. */
    private fun run(f: Feature, vararg args: String) {
        busy += f.key
        switches[f.key]?.let { it.isEnabled = false; it.summary = getString(R.string.feature_working) }
        io.execute {
            val answer = runCatching { RootShell.shizukaJson(*args) }
            main.post {
                busy -= f.key
                if (!isAdded) return@post
                val message = answer.fold({ it.optString("message") }, { it.message ?: it.toString() })
                if (message.isNotEmpty()) Toasts.show(requireContext(), message)
                refresh()
            }
        }
    }

    companion object {
        private const val POLL_MS = 3000L
    }
}
