// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.booleanOrNull
import dev.shizuka.galaxy.core.intOrNull
import dev.shizuka.galaxy.core.longOrNull
import dev.shizuka.galaxy.core.numbers
import dev.shizuka.galaxy.core.stringOrNull
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * The main screen (design #10), top to bottom:
 * - Status: the earbuds, the codec (tap to choose: A2DP formats, or the LE Audio
 *   codec), the connection (LE Audio / A2DP, when aptX Adaptive LE is on), and
 *   the encoder's quality now with what the quality lock does.
 * - Signal and bitrate while streaming, with 20 s graphs.
 * - Quality lock for the connected earbuds: per mode over A2DP, the QHS range over LE Audio.
 * - Features with their trials, and "Apply now" after a reboot.
 * - App: the playback notification and the module.
 *
 * Everything goes through the `shizuka` CLI as root ([RootShell]); the
 * screen streams status updates from it while visible.
 */
class MainFragment : PreferenceFragmentCompat() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val retryWatch = Runnable { if (isResumed) startWatch() }
    @Volatile private var watchProcess: Process? = null
    @Volatile private var watchThread: Thread? = null

    private lateinit var device: Preference
    private lateinit var codecRow: Preference
    private lateinit var quality: Preference
    private lateinit var linkCategory: PreferenceCategory
    private lateinit var linkNow: Preference
    private lateinit var linkGraph: LinkGraphPreference
    private lateinit var levelCategory: PreferenceCategory
    private val levels = mutableMapOf<String, SeekBarPreference>()
    private lateinit var leQualityRow: Preference
    private lateinit var levelsFooter: Preference
    private lateinit var featureCategory: PreferenceCategory
    private lateinit var applyRow: Preference
    private val switches = mutableMapOf<String, SwitchPreferenceCompat>()
    private val trialRows = mutableMapOf<String, Preference>()
    private lateinit var appCategory: PreferenceCategory
    private lateinit var notifySwitch: SwitchPreferenceCompat
    private lateinit var helper: Preference

    /** Requests in flight (see [Busy]); their rows stay disabled until the answer. */
    private val busy = mutableSetOf<String>()
    private var now: Now? = null
    private var lockAddress: String? = null
    private var lockSettings = JSONObject()
    private var reportedSwitch = 0L

    private object Busy {
        const val APPLY = "apply"
        const val NOTIFY = "notify"
        const val CODEC = "codec"
        const val LE_PRIORITY = "le-priority"
        const val LE_QUALITY = "le-quality"
        const val LE_CONNECTION = "le-connection"
        fun feature(key: String) = "feature-$key"
    }

    private val leBusy get() = busy.any { it.startsWith("le-") }

    /** One status frame from the CLI, read once. */
    private class Now(s: JSONObject) {
        val running = s.optBoolean("helper_running")
        val moduleVersion: String? = s.stringOrNull("module_version")
        val oldModule = s.optBoolean("old_module_present")
        val h: JSONObject? = s.optJSONObject("helper_status")
        /** The active A2DP device; when there is one, it is what plays. */
        val dev: JSONObject? = h?.optJSONObject("device")
        val qlea: JSONObject? = h?.optJSONObject("qlea")
        /** The active LE Audio device, when no A2DP device is active. */
        val leDev: JSONObject? = qlea?.optJSONObject("le_device")?.takeIf { dev == null }
        val link: JSONObject? = h?.optJSONObject("link")
        fun feature(key: String): JSONObject? = h?.optJSONObject("features")?.optJSONObject(key)
        /** aptX Adaptive LE is on and applied, so its LE settings matter. */
        val qleaOn = feature("qlea")?.let { it.optString("phase") != "off" && !it.optBoolean("pending_apply") } == true
        val connected = dev != null || leDev != null
        val name: String? = (dev ?: leDev)?.let { it.stringOrNull("name") ?: it.stringOrNull("address") }
        /** The Classic lock level the open graph holds, or 0 when none holds. */
        val lockHeld: Int = h?.optJSONObject("quality_lock")?.takeIf { it.optString("graph") == "ok" }?.optInt("level") ?: 0
    }

    /** A codec and format the A2DP picker offers; [family]/[codecMode] are the CLI's words. */
    private data class Choice(val label: String, val family: String, val codecMode: String, val rate: Int, val bits: Int)

    /** One entry of a single-choice dialog, with an optional second line. */
    private class Option<T>(val value: T, val label: String, val note: String? = null)

    /** A choice of the LE settings, as the CLI's key and its two lines in the dialog. */
    private class Labeled(val key: String, val label: Int, val note: Int)

    private val lockModes = listOf("hq96" to R.string.level_hq96, "hq48" to R.string.level_hq48, "lossless" to R.string.level_lossless)
    private val lePriorities = listOf(
        Labeled("48k", R.string.le_codec_48k, R.string.le_codec_48k_note),
        Labeled("96k", R.string.le_codec_96k, R.string.le_codec_96k_note),
        Labeled("lc3", R.string.le_codec_lc3, R.string.le_codec_lc3_note),
    )
    private val leQualities = listOf(
        Labeled("auto5", R.string.le_quality_auto5, R.string.le_quality_auto5_note),
        Labeled("auto6", R.string.le_quality_auto6, R.string.le_quality_auto6_note),
        Labeled("lock5", R.string.le_quality_lock5, R.string.le_quality_lock5_note),
        Labeled("lock4", R.string.le_quality_lock4, R.string.le_quality_lock4_note),
        Labeled("lock3", R.string.le_quality_lock3, R.string.le_quality_lock3_note),
    )

    /** The label of [key], or of the first (default) entry for an unknown key. */
    private fun List<Labeled>.label(key: String?) = getString((firstOrNull { it.key == key } ?: first()).label)
    private fun List<Labeled>.options() = map { Option(it.key, getString(it.label), getString(it.note)) }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = preferenceManager.context
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx)

        val status = category(R.string.section_now)
        // The earbuds and how they are connected; tap to switch LE Audio / A2DP.
        device = row(status, R.string.now_device) { pickConnection() }
        codecRow = row(status, R.string.now_codec) { pickCodec() }.apply { isVisible = false }
        quality = row(status, R.string.now_quality) { showDetails() }

        linkCategory = category(R.string.section_link).apply { isVisible = false }
        linkNow = row(linkCategory, R.string.link_now)
        linkGraph = LinkGraphPreference(ctx).also { linkCategory.addPreference(it) }

        levelCategory = category(R.string.section_levels).apply { isVisible = false }
        for ((mode, title) in lockModes) {
            levels[mode] = SeekBarPreference(ctx).apply {
                setTitle(title)
                isPersistent = false
                min = 0
                max = 5
                showSeekBarValue = false
                updatesContinuously = false
                setOnPreferenceChangeListener { p, value -> setLevel(mode, p as SeekBarPreference, value as Int); true }
                levelCategory.addPreference(this)
            }
        }
        leQualityRow = row(levelCategory, R.string.level_le) { pickLeQuality() }
        levelsFooter = Preference(ctx).apply {
            isSelectable = false
            isPersistent = false
            levelCategory.addPreference(this)
        }

        featureCategory = category(R.string.section_features)
        // After a reboot, features that are on wait here to be applied together.
        applyRow = row(featureCategory, R.string.apply_row) { applyAll() }.apply { isVisible = false }
        for (f in FeatureLabels.ALL) {
            switches[f.key] = SwitchPreferenceCompat(ctx).apply {
                setTitle(f.title)
                setSummary(f.summary)
                isPersistent = false
                isEnabled = false
                setOnPreferenceChangeListener { _, value -> askToggle(f, value as Boolean); false }
                featureCategory.addPreference(this)
            }
            trialRows[f.key] = row(featureCategory, 0) { askTrial(f) }.apply { isVisible = false }
        }

        appCategory = category(R.string.section_app)
        notifySwitch = SwitchPreferenceCompat(ctx).apply {
            setTitle(R.string.status_notify_title)
            setSummary(R.string.status_notify_summary)
            isPersistent = false
            isEnabled = false
            setOnPreferenceChangeListener { _, value -> setStatusNotification(value as Boolean); false }
            appCategory.addPreference(this)
        }
        helper = row(appCategory, R.string.now_helper)
    }

    private fun category(title: Int) = PreferenceCategory(preferenceManager.context).apply {
        setTitle(title)
        isPersistent = false
        preferenceScreen.addPreference(this)
    }

    // Selectable even without an action: One UI greys out rows that are not.
    private fun row(parent: PreferenceCategory, title: Int, onClick: (() -> Unit)? = null) = Preference(preferenceManager.context).apply {
        if (title != 0) setTitle(title)
        isPersistent = false
        onClick?.let { action -> setOnPreferenceClickListener { action(); true } }
        parent.addPreference(this)
    }

    override fun onResume() {
        super.onResume()
        loadLevels()
        startWatch()
    }

    override fun onPause() {
        super.onPause()
        stopWatch()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopWatch()
        io.shutdownNow()
    }

    // --- Status stream ---

    private fun loadLevels() {
        io.execute {
            val settings = runCatching { RootShell.shizukaJson("lock") }.getOrNull() ?: return@execute
            main.post {
                if (!isAdded) return@post
                lockSettings = settings.optJSONObject("quality_lock") ?: JSONObject()
                lockAddress = null // re-apply slider positions on next status frame
            }
        }
    }

    private fun startWatch() {
        main.removeCallbacks(retryWatch)
        if (watchThread?.isAlive == true) return
        val t = Thread({
            var gotFrame = false
            var p: Process? = null
            try {
                p = RootShell.start("--json", "status", "--observe", "--watch")
                watchProcess = p
                p.outputStream.close()
                p.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (watchThread !== Thread.currentThread()) break
                        val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                        gotFrame = true
                        main.post { if (isAdded) show(Now(obj)) }
                    }
                }
                p.waitFor()
            } catch (_: Throwable) {
                // Handled below if still active.
            } finally {
                p?.destroy()
                if (watchProcess === p) watchProcess = null
                if (watchThread === Thread.currentThread()) {
                    watchThread = null
                    main.post {
                        if (!isAdded) return@post
                        if (!gotFrame) showNoRoot()
                        if (isResumed) main.postDelayed(retryWatch, POLL_MS)
                    }
                }
            }
        }, "status-watch").apply { isDaemon = true }
        watchThread = t
        t.start()
    }

    private fun stopWatch() {
        main.removeCallbacks(retryWatch)
        val p = watchProcess
        watchProcess = null
        watchThread = null
        p?.destroy()
    }

    private fun refresh() {
        io.execute {
            val status = runCatching { RootShell.shizukaJson("status", "--observe") }
            main.post {
                if (!isAdded) return@post
                status.fold({ show(Now(it)) }, { showNoRoot() })
            }
        }
    }

    /** Shows the last frame again, e.g. after [busy] changed. */
    private fun redraw() = now?.let(::show)

    private fun showNoRoot() {
        now = null
        (activity as? MainActivity)?.setSubtitle(getString(R.string.status_no_root_short))
        device.title = getString(R.string.now_device)
        device.summary = getString(R.string.status_no_root)
        for (p in listOf(codecRow, quality, linkCategory, levelCategory, applyRow)) p.isVisible = false
        switches.values.forEach { it.isEnabled = false }
        notifySwitch.isEnabled = false
        helper.summary = null
    }

    private fun show(n: Now) {
        now = n
        val nowText = nowText(n)
        device.title = n.name ?: getString(R.string.now_device)
        device.summary = when {
            Busy.LE_CONNECTION in busy -> getString(R.string.mode_switching)
            !n.connected -> getString(R.string.now_no_device)
            else -> getString(if (n.leDev != null) R.string.connection_le else R.string.connection_a2dp)
        }
        device.isEnabled = !leBusy
        (activity as? MainActivity)?.setSubtitle(if (n.running) nowText else getString(R.string.helper_stopped_short))
        showCodecRow(n, nowText)
        quality.isVisible = n.connected
        quality.summary = listOfNotNull(encoderText(n), lockLine(n)).joinToString("\n")
        showLink(n)
        showLevels(n)
        showFeatures(n)
        helper.summary = getString(if (n.running) R.string.helper_running else R.string.helper_stopped,
            n.moduleVersion ?: getString(R.string.status_not_installed)) +
            if (n.oldModule) "\n" + getString(R.string.status_old_module) else ""
        notifySwitch.isEnabled = n.running && Busy.NOTIFY !in busy
        if (Busy.NOTIFY !in busy) notifySwitch.isChecked = n.h?.optBoolean("status_notification") == true
    }

    /** What plays now: the A2DP codec and format, or aptX Adaptive LE / LE Audio. */
    private fun nowText(n: Now): String {
        n.dev?.let { return codecText(it) }
        if (n.leDev == null) return getString(R.string.now_no_device)
        val q = n.link?.takeIf { it.optBoolean("active") }?.optJSONObject("qlea") ?: return getString(R.string.now_le_audio)
        val rate = q.intOrNull("sample_rate_hz") ?: return getString(R.string.now_le_audio)
        return getString(R.string.now_qlea, CodecLabels.khz(rate)) + if (n.link?.optBoolean("lossless") == true) " · Lossless" else ""
    }

    private fun codecText(dev: JSONObject): String {
        val name = CodecLabels.name(requireContext(), dev.optInt("codec_type", -1), dev.optLong("codec_specific1"))
        return "$name · ${CodecLabels.khz(dev.optInt("sample_rate_hz"))} kHz / ${dev.optInt("bits_per_sample")} bit"
    }

    // --- Codec ---

    private fun showCodecRow(n: Now, nowText: String) {
        when {
            n.dev != null -> {
                val choices = choices(n.dev)
                codecRow.isVisible = n.running && choices.isNotEmpty()
                codecRow.summary = choices.firstOrNull { isCurrent(it, n.dev) }?.label ?: getString(R.string.mode_other)
                showSwitch(n.h?.optJSONObject("codec_switch"), choices)
            }
            n.leDev != null && n.qleaOn -> {
                codecRow.isVisible = n.running
                codecRow.isEnabled = !leBusy
                // What plays while streaming (a fallback shows here), else the chosen priority.
                val streaming = n.link?.optBoolean("active") == true && n.link.optJSONObject("qlea") != null
                codecRow.summary = when {
                    Busy.LE_PRIORITY in busy -> getString(R.string.le_codec_working)
                    streaming -> nowText
                    else -> lePriorities.label(n.qlea?.optString("priority"))
                }
            }
            else -> codecRow.isVisible = false
        }
    }

    /**
     * The helper takes one codec switch at a time: while one is pending the
     * row says where it is going and cannot be tapped; a switch that Android
     * did not apply is reported once.
     */
    private fun showSwitch(sw: JSONObject?, choices: List<Choice>) {
        val pending = sw?.optString("state") == "pending" || Busy.CODEC in busy
        codecRow.isEnabled = !pending
        if (Busy.CODEC in busy) codecRow.summary = getString(R.string.mode_switching)
        if (sw == null) return
        val label = choices.firstOrNull {
            it.family == sw.optString("family") && (it.family != "adaptive" || it.codecMode == sw.optString("mode")) &&
                it.rate == sw.optInt("sample_rate_hz") && it.bits == sw.optInt("bits_per_sample")
        }?.label ?: "${sw.optString("family")} ${CodecLabels.khz(sw.optInt("sample_rate_hz"))} kHz"
        if (sw.optString("state") == "pending") codecRow.summary = getString(R.string.mode_switching_to, label)
        val at = sw.optLong("requested_ms")
        if (sw.optString("state") == "failed" && at != reportedSwitch && System.currentTimeMillis() - at < 60_000) {
            reportedSwitch = at
            Toasts.show(requireContext(), getString(R.string.mode_switch_failed, label))
        }
    }

    /** aptX Lossless, and aptX Adaptive HQ and LL at each rate, as far as the earbuds offer them. */
    private fun choices(dev: JSONObject): List<Choice> {
        val list = dev.optJSONArray("choices") ?: return emptyList()
        val out = mutableListOf<Choice>()
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            val rates = c.optJSONArray("sample_rates_hz").numbers().mapNotNull { it?.toInt() }
            val bits = c.optJSONArray("bits_per_sample").numbers().mapNotNull { it?.toInt() }
            val b = bits.maxOrNull() ?: continue
            when (c.optString("family")) {
                "lossless" -> if (44100 in rates && 16 in bits) out += Choice(
                    getString(R.string.mode_lossless, "44.1", 16), "lossless", "hq", 44100, 16)
                "adaptive" -> {
                    val sorted = rates.sortedDescending()
                    for (r in sorted) out += Choice(getString(R.string.mode_hq, CodecLabels.khz(r), b), "adaptive", "hq", r, b)
                    // LL is not limited to 48 kHz: on SM-S931Z the DSP took LL at 44.1 and 96 kHz too.
                    for (r in sorted) out += Choice(getString(R.string.mode_ll, CodecLabels.khz(r), b), "adaptive", "ll", r, b)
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

    private fun pickCodec() {
        val n = now ?: return
        if (n.dev == null) {
            // Unlike the A2DP codec, this restarts Bluetooth: say so before the pick.
            pick(R.string.le_codec_title, lePriorities.options(), n.qlea?.optString("priority")) { key ->
                request(Busy.LE_PRIORITY, "qlea", "priority", key) { null }
            }
            return
        }
        val list = choices(n.dev)
        pick(R.string.now_codec, list.map { Option(it, it.label) }, list.firstOrNull { isCurrent(it, n.dev) }) { c ->
            request(Busy.CODEC, "codec", c.family, c.codecMode, c.rate.toString(), c.bits.toString()) { null }
        }
    }

    private fun pickConnection() {
        // Switching needs aptX Adaptive LE: without it LE Audio only has LC3.
        val n = now?.takeIf { it.running && it.qleaOn } ?: return
        val address = (n.leDev ?: n.dev)?.stringOrNull("address") ?: return
        val options = listOf(
            Option("le", getString(R.string.connection_le), getString(R.string.connection_le_note)),
            Option("a2dp", getString(R.string.connection_a2dp), getString(
                if (n.feature("aptx")?.optString("phase") == "on") R.string.connection_a2dp_note else R.string.connection_a2dp_stock_note)),
        )
        // Choosing LE Audio again repairs the policy, so the current entry can be picked too.
        pick(R.string.now_connection, options, if (n.leDev != null) "le" else "a2dp", reselect = true) { mode ->
            request(Busy.LE_CONNECTION, "qlea", "transport", mode, address) { null }
        }
    }

    // --- Quality ---

    /** The encoder's level and bitrate now, locked or not. */
    private fun encoderText(n: Now): String {
        val link = n.link ?: return getString(R.string.quality_reading)
        if (!link.optBoolean("active")) return getString(R.string.quality_idle)
        val level = link.intOrNull("level")
        val levelText = when {
            level != null && link.optBoolean("lossless") -> getString(R.string.quality_level_lossless, level)
            level != null -> getString(R.string.quality_level, level)
            n.lockHeld > 0 -> getString(R.string.quality_level_locked, n.lockHeld)
            else -> getString(R.string.quality_level_unknown)
        }
        val kbps = link.longOrNull("bitrate_bps")?.let { getString(R.string.kbps, it / 1000) }
        // Over LE the QHS is usually the level; show it only when they differ.
        val qhs = link.optJSONObject("qlea")?.intOrNull("qhs_level")?.takeIf { it != level }?.let { getString(R.string.link_qhs, it) }
        return listOfNotNull(levelText, kbps, qhs).joinToString(" · ")
    }

    /** What the quality lock does for what plays now. */
    private fun lockLine(n: Now): String? = when {
        n.dev != null -> getString(R.string.quality_lock_line, classicLockText(n).substringBefore('\n'))
        n.leDev != null && n.qleaOn -> getString(R.string.quality_setting_line, leQualities.label(n.qlea?.optString("quality")))
        else -> null
    }

    /** Whether the Classic lock really holds now, not just what is set (design #10). */
    private fun classicLockText(n: Now): String {
        val h = n.h ?: return getString(R.string.lock_unknown)
        if (n.feature("quality_lock")?.optString("phase") == "off") return getString(R.string.lock_feature_off)
        val q = h.optJSONObject("quality_lock") ?: return getString(R.string.lock_unknown)
        val mode = q.stringOrNull("mode") ?: return getString(R.string.lock_not_lockable)
        val level = q.optInt("level")
        if (level == 0) return getString(R.string.lock_off_for_mode, getString(lockModes.firstOrNull { it.first == mode }?.second ?: R.string.level_lossless))
        val hook = h.optJSONObject("hal_hook") ?: return getString(R.string.lock_no_hook, level)
        val state = when (q.optString("graph")) {
            "ok" -> getString(R.string.lock_applied, level)
            "none" -> getString(R.string.lock_waiting, level)
            "init_failed" -> getString(R.string.lock_failed, level, hook.optString("last_result"))
            else -> getString(R.string.lock_reopening, level)
        }
        return state + "\n" + getString(R.string.lock_counts, hook.optLong("applied"), hook.optLong("rate_mismatch"), q.optInt("restarts"))
    }

    /** The raw Classic lock state: control file values, graph check and the hook's record in the HAL. */
    private fun showDetails() {
        val h = now?.takeIf { it.dev != null }?.h ?: return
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

    // --- Signal ---

    /** RSSI and bitrate now, and their last 20 seconds as 10 Hz graphs; nothing while not streaming. */
    private fun showLink(n: Now) {
        linkCategory.isVisible = n.running && n.connected
        if (!linkCategory.isVisible) return
        val link = n.link
        val active = link?.optBoolean("active") == true
        linkGraph.isVisible = active
        if (link == null || !active) {
            linkNow.summary = getString(if (link == null) R.string.quality_reading else R.string.quality_idle)
            return
        }
        val noRssi = getString(if (n.lockHeld > 0) R.string.link_no_rssi_locked else R.string.link_no_rssi)
        val qlea = link.optJSONObject("qlea")
        linkNow.summary = if (qlea != null) qleaLinkText(link, qlea) else listOfNotNull(
            link.intOrNull("rssi_dbm")?.let { getString(R.string.link_rssi, it) } ?: noRssi,
            link.longOrNull("bitrate_bps")?.let { getString(R.string.link_bitrate, it / 1000) },
            link.longOrNull("target_bps")?.let { getString(R.string.link_target, it / 1000) },
            getString(R.string.link_wifi).takeIf { link.booleanOrNull("wifi_24ghz") == true },
        ).joinToString("\n")
        val history = link.optJSONObject("history") ?: JSONObject()
        fun series(k: String) = history.optJSONArray(k).numbers()
        linkGraph.update { g ->
            g.rssiTitle = getString(R.string.link_graph_rssi)
            // Only the A2DP encoder has a target (the dashed line).
            g.bitrateTitle = getString(if (qlea != null) R.string.link_graph_bitrate_le else R.string.link_graph_bitrate)
            g.rssi = series("rssi_dbm").map { it?.toInt() }
            g.bitrate = series("bitrate_kbps").map { it?.toLong() }
            g.target = series("target_kbps").map { it?.toLong() }
            g.noRssi = noRssi
            g.lostTitle = getString(R.string.link_graph_lost)
            g.lost = if (qlea != null) series("lost_per_s").map { it?.toDouble() } else emptyList()
        }
    }

    /** aptX Adaptive LE: per-earbud RSSI, retransmits and losses from the controller's IMCL reports. */
    private fun qleaLinkText(link: JSONObject, q: JSONObject): String {
        val ears = q.optJSONArray("ears")
        fun pair(k: String, fmt: (Double) -> String): String? {
            val (l, r) = (0..1).map { i -> ears?.optJSONObject(i)?.let { e -> if (e.isNull(k)) null else e.optDouble(k) } }
            if (l == null && r == null) return null
            return getString(R.string.link_ears, l?.let(fmt) ?: "–", r?.let(fmt) ?: "–")
        }
        val payload = q.intOrNull("payload_bytes")
        return listOfNotNull(
            pair("rssi_dbm") { it.toInt().toString() }?.let { getString(R.string.link_rssi_ears, it) } ?: getString(R.string.link_no_rssi),
            link.longOrNull("bitrate_bps")?.let { b ->
                if (payload != null) getString(R.string.link_bitrate_payload, b / 1000, payload) else getString(R.string.link_bitrate, b / 1000)
            },
            pair("retransmit_pct") { "%.1f".format(it) }?.let { getString(R.string.link_retransmit, it) },
            pair("lost_per_s") { "%.1f".format(it) }?.let { getString(R.string.link_lost, it, q.optLong("lost_total")) },
            getString(R.string.link_wifi).takeIf { link.booleanOrNull("wifi_24ghz") == true },
        ).joinToString("\n")
    }

    // --- Quality lock levels ---

    /** Over A2DP: a level per mode for these earbuds. Over LE Audio: the QHS range. */
    private fun showLevels(n: Now) {
        val classic = n.dev != null && n.feature("quality_lock")?.optBoolean("available") == true
        val le = n.leDev != null && n.qleaOn
        levelCategory.isVisible = n.running && (classic || le)
        if (!levelCategory.isVisible) return
        // Classic levels are per earbuds; the LE setting is one for all.
        levelCategory.title = n.name?.takeIf { classic }?.let { getString(R.string.section_levels_for, it) } ?: getString(R.string.section_levels)
        levels.values.forEach { it.isVisible = classic }
        leQualityRow.isVisible = le
        levelsFooter.summary = getString(if (le) R.string.levels_footer_le else R.string.levels_footer)
        if (le) {
            leQualityRow.isEnabled = !leBusy
            leQualityRow.summary = if (Busy.LE_QUALITY in busy) getString(R.string.mode_switching)
                else leQualities.label(n.qlea?.optString("quality"))
        }
        val address = n.dev?.stringOrNull("address")
        if (classic && address != null && address != lockAddress) {
            lockAddress = address
            val saved = lockSettings.optJSONObject(address.uppercase())
            for ((mode, _) in lockModes) levels[mode]?.let { bar ->
                bar.value = saved?.optInt(mode, 0) ?: 0
                bar.summary = levelText(bar.value)
            }
        }
    }

    private fun levelText(level: Int) = if (level == 0) getString(R.string.level_off) else getString(R.string.level_n, level)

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

    private fun pickLeQuality() {
        val n = now ?: return
        pick(R.string.level_le, leQualities.options(), n.qlea?.optString("quality")) { key ->
            request(Busy.LE_QUALITY, "qlea", "quality", key) { answer ->
                getString(if (answer.optString("message").contains("applied now")) R.string.le_quality_applied else R.string.le_quality_next)
            }
        }
    }

    // --- Features ---

    private fun showFeatures(n: Now) {
        for (f in FeatureLabels.ALL) showFeature(f, n.feature(f.key), n.running)
        val waiting = FeatureLabels.ALL.filter { n.feature(it.key)?.optBoolean("pending_apply") == true }
        applyRow.isVisible = n.running && (waiting.isNotEmpty() || Busy.APPLY in busy)
        applyRow.isEnabled = Busy.APPLY !in busy
        applyRow.summary = if (Busy.APPLY in busy) getString(R.string.feature_working)
            else getString(R.string.apply_row_summary, waiting.joinToString(" / ") { getString(it.title) })
    }

    private fun showFeature(f: FeatureLabels.Feature, x: JSONObject?, running: Boolean) {
        val sw = switches.getValue(f.key)
        val trial = trialRows.getValue(f.key)
        val phase = x?.optString("phase") ?: "off"
        val available = x?.optBoolean("available") == true
        val working = Busy.feature(f.key) in busy
        sw.isChecked = phase != "off"
        sw.isEnabled = running && available && !working
        // Why it went off by itself (failed, rolled back, crashed), with when.
        val note = x?.stringOrNull("note")?.let { text ->
            val t = FeatureLabels.humanize(requireContext(), text)
            x.longOrNull("note_ms")?.takeIf { it > 0 }?.let { getString(R.string.feature_note, timeText(it), t) } ?: t
        }
        sw.summary = when {
            working -> getString(R.string.feature_working)
            x == null -> getString(f.summary)
            !available -> getString(R.string.feature_unsupported, FeatureLabels.humanize(requireContext(), x.optString("unsupported_reason")))
            x.optBoolean("pending_apply") -> getString(R.string.feature_pending)
            phase == "off" && note != null -> getString(f.summary) + "\n" + note
            else -> getString(f.summary)
        }
        trial.isVisible = phase == "trial"
        if (phase == "trial") {
            val left = x!!.optLong("trial_remaining_s")
            trial.title = getString(R.string.trial_row_title, getString(f.title))
            trial.summary = getString(R.string.trial_row_summary, left / 60, left % 60)
        }
    }

    private fun timeText(ms: Long): String = DateUtils.formatDateTime(requireContext(), ms,
        DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(ms)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)

    private fun askToggle(f: FeatureLabels.Feature, on: Boolean) {
        val title = getString(f.title)
        AlertDialog.Builder(requireContext())
            .setTitle(getString(if (on) R.string.toggle_on_title else R.string.toggle_off_title, title))
            .setMessage(if (on) R.string.toggle_on_message else R.string.toggle_off_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (on) R.string.toggle_on else R.string.toggle_off) { _, _ ->
                request(Busy.feature(f.key), "feature", f.key, if (on) "on" else "off") { answer ->
                    when {
                        !on -> getString(R.string.feature_off_done, title)
                        answer.optString("message").contains("trial") -> getString(R.string.feature_trial_started, title)
                        else -> getString(R.string.feature_on_done, title)
                    }
                }
            }
            .show()
    }

    private fun askTrial(f: FeatureLabels.Feature) {
        val title = getString(f.title)
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.trial_title, title))
            .setMessage(R.string.trial_text)
            .setNeutralButton(R.string.trial_rollback) { _, _ ->
                request(Busy.feature(f.key), "trial", "rollback", f.key) { getString(R.string.trial_rolled_back, title) }
            }
            .setPositiveButton(R.string.trial_confirm) { _, _ ->
                request(Busy.feature(f.key), "trial", "confirm", f.key) { getString(R.string.trial_confirmed, title) }
            }
            .show()
    }

    /** Applies every feature waiting since the phone started, with one Bluetooth/audio restart. */
    private fun applyAll() = request(Busy.APPLY, "apply") { getString(R.string.apply_done) }

    private fun setStatusNotification(enabled: Boolean) {
        notifySwitch.isChecked = enabled
        request(Busy.NOTIFY, "notify", if (enabled) "on" else "off") { null }
    }

    // --- Requests and dialogs ---

    /**
     * Runs a CLI request (it may restart Bluetooth and take a while) with [key]
     * marked busy, then shows [done]'s message, or the helper's reason on failure.
     */
    private fun request(key: String, vararg args: String, done: (JSONObject) -> String?) {
        busy += key
        redraw()
        io.execute {
            val answer = runCatching { RootShell.shizukaJson(*args) }
            main.post {
                busy -= key
                if (!isAdded) return@post
                val message = answer.fold(done) {
                    getString(R.string.request_failed, FeatureLabels.humanize(requireContext(), it.message ?: it.toString()))
                }
                message?.let { Toasts.show(requireContext(), it) }
                redraw()
                refresh()
            }
        }
    }

    /** A single-choice dialog with [current] checked; picking it again does nothing unless [reselect]. */
    private fun <T> pick(title: Int, options: List<Option<T>>, current: T?, reselect: Boolean = false, onPick: (T) -> Unit) {
        if (options.isEmpty()) return
        val checked = options.indexOfFirst { it.value == current }
        val items = options.map { twoLines(it.label, it.note) }.toTypedArray<CharSequence>()
        var dialog: AlertDialog? = null
        dialog = AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setSingleChoiceItems(items, checked) { _, which ->
                dialog?.dismiss()
                if (which != checked || reselect) onPick(options[which].value)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** [label] with [note] under it, smaller and in the secondary text colour. */
    private fun twoLines(label: String, note: String?): CharSequence {
        if (note == null) return label
        val tv = TypedValue()
        requireContext().theme.resolveAttribute(android.R.attr.textColorSecondary, tv, true)
        val color = if (tv.resourceId != 0) requireContext().getColor(tv.resourceId) else tv.data
        return SpannableStringBuilder(label).append('\n').apply {
            val start = length
            append(note)
            setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    companion object {
        private const val POLL_MS = 2000L
    }
}
