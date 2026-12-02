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
 * ([RootShell]); the screen streams status updates from it while visible.
 */
class MainFragment : PreferenceFragmentCompat() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val retryWatch = Runnable { if (isResumed) startWatch() }
    @Volatile private var watchProcess: Process? = null
    @Volatile private var watchThread: Thread? = null

    private lateinit var device: Preference
    private lateinit var mode: Preference
    private lateinit var quality: Preference
    private lateinit var notifySwitch: SwitchPreferenceCompat
    private lateinit var helper: Preference
    private lateinit var linkCategory: PreferenceCategory
    private lateinit var linkNow: Preference
    private lateinit var linkGraph: LinkGraphPreference
    private lateinit var featureCategory: PreferenceCategory
    private lateinit var applyRow: Preference
    private var applyBusy = false
    private lateinit var qleaCategory: PreferenceCategory
    private lateinit var qleaPriorityRow: Preference
    private lateinit var qleaQhsRow: Preference
    private lateinit var qleaTransportRow: Preference
    private var qleaBusy = false
    private lateinit var levelCategory: PreferenceCategory
    private val switches = mutableMapOf<String, SwitchPreferenceCompat>()
    private val trialRows = mutableMapOf<String, Preference>()
    private val levels = mutableMapOf<String, SeekBarPreference>()

    /** Features with a request in flight; their switches stay disabled. */
    private val busy = mutableSetOf<String>()
    private var notifyBusy = false
    private var lockAddress: String? = null
    private var lockSettings = JSONObject()
    private var lastHelperStatus: JSONObject? = null
    private var lastDevice: JSONObject? = null
    private var lastLeDevice: JSONObject? = null
    private var lastQleaPriority: String = "48k"
    private var lastQleaQhs: String = "qhs5"
    private var reportedSwitch = 0L

    /** A codec and format the picker offers; [family]/[codecMode] are the CLI's words. */
    private data class Choice(val label: String, val family: String, val codecMode: String, val rate: Int, val bits: Int)

    private data class Feature(val key: String, val title: Int, val summary: Int)

    private val featureList = listOf(
        Feature("quality_lock", R.string.feature_quality_lock, R.string.feature_quality_lock_summary),
        Feature("aptx", R.string.feature_aptx, R.string.feature_aptx_summary),
        Feature("controller_fw", R.string.feature_controller_fw, R.string.feature_controller_fw_summary),
        Feature("qlea", R.string.feature_qlea, R.string.feature_qlea_summary),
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
        quality = row(now, R.string.now_quality).apply { setOnPreferenceClickListener { showDetails(); true } }
        notifySwitch = SwitchPreferenceCompat(ctx).apply {
            key = "status_notification"
            setTitle(R.string.status_notify_title)
            setSummary(R.string.status_notify_summary)
            isPersistent = false
            isEnabled = false
            setOnPreferenceChangeListener { _, value -> setStatusNotification(value as Boolean); false }
        }
        now.addPreference(notifySwitch)
        helper = row(now, R.string.now_helper)

        linkCategory = category(R.string.section_link)
        linkNow = row(linkCategory, R.string.link_now)
        linkGraph = LinkGraphPreference(ctx).also { linkCategory.addPreference(it) }
        linkCategory.isVisible = false

        featureCategory = category(R.string.section_features)
        // After a reboot, features that are on wait here to be applied together.
        applyRow = Preference(ctx).apply {
            key = "apply"
            setTitle(R.string.apply_row)
            isPersistent = false
            isVisible = false
            setOnPreferenceClickListener { applyAll(); true }
        }
        featureCategory.addPreference(applyRow)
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

        qleaCategory = category(R.string.section_qlea)
        qleaPriorityRow = row(qleaCategory, R.string.qlea_priority_title).apply {
            setOnPreferenceClickListener { pickQleaPriority(); true }
        }
        qleaQhsRow = row(qleaCategory, R.string.qlea_qhs_title).apply {
            setOnPreferenceClickListener { pickQleaQhs(); true }
        }
        qleaTransportRow = row(qleaCategory, R.string.qlea_transport_title).apply {
            setOnPreferenceClickListener { pickQleaTransport(); true }
        }
        qleaCategory.isVisible = false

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
                        main.post { if (isAdded) show(obj) }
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

    private fun refresh(withLevels: Boolean = false) {
        if (withLevels) loadLevels()
        io.execute {
            val status = runCatching { RootShell.shizukaJson("status", "--observe") }
            main.post {
                if (!isAdded) return@post
                status.fold(::show, { showNoRoot() })
            }
        }
    }

    private fun showNoRoot() {
        (activity as? MainActivity)?.setSubtitle(getString(R.string.status_no_root_short))
        device.summary = getString(R.string.status_no_root)
        quality.summary = null
        notifySwitch.isEnabled = false
        helper.summary = null
        linkCategory.isVisible = false
        qleaCategory.isVisible = false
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
        val qleaObj = h?.optJSONObject("qlea")
        val leDev = qleaObj?.optJSONObject("le_device")
        lastLeDevice = leDev
        val codec = dev?.let { codecText(it) }
        val leSummary = leDev?.let { getString(R.string.now_le_audio, qleaPriorityShort(qleaObj.optString("priority", "48k"))) }
        device.title = dev?.optString("name")?.ifEmpty { null }
            ?: leDev?.optString("name")?.ifEmpty { null }
            ?: getString(R.string.now_device)
        device.summary = codec ?: leSummary ?: getString(R.string.now_no_device)
        lastDevice = dev
        val choices = dev?.let { choices(it) }.orEmpty()
        mode.isVisible = choices.isNotEmpty() && running
        mode.summary = choices.firstOrNull { isCurrent(it, dev!!) }?.label ?: getString(R.string.mode_other)
        showSwitch(h?.optJSONObject("codec_switch"), choices)
        (activity as? MainActivity)?.setSubtitle(
            if (!running) getString(R.string.helper_stopped_short) else codec ?: leSummary ?: getString(R.string.now_no_device))

        val features = h?.optJSONObject("features")
        val link = h?.optJSONObject("link")
        quality.summary = qualityText(h, link) + "\n" + getString(R.string.quality_lock_line,
            lockText(h, features?.optJSONObject("quality_lock")).substringBefore('\n'))
        notifySwitch.isEnabled = running && !notifyBusy
        if (!notifyBusy) notifySwitch.isChecked = h?.optBoolean("status_notification") == true
        showLink(h, link, (dev != null || leDev != null) && running)
        for (f in featureList) showFeature(f, features?.optJSONObject(f.key), running)
        val waiting = featureList.filter { features?.optJSONObject(it.key)?.optBoolean("pending_apply") == true }
        applyRow.isVisible = running && (waiting.isNotEmpty() || applyBusy)
        applyRow.isEnabled = !applyBusy
        applyRow.summary = if (applyBusy) getString(R.string.feature_working)
            else getString(R.string.apply_row_summary, waiting.joinToString(" / ") { getString(it.title) })

        val qleaFeat = features?.optJSONObject("qlea")
        val qleaVisible = running && (qleaFeat?.optBoolean("available") == true || qleaFeat?.optString("phase", "off") != "off")
        qleaCategory.isVisible = qleaVisible
        if (qleaVisible) {
            lastQleaPriority = qleaObj?.optString("priority", "48k") ?: "48k"
            lastQleaQhs = qleaObj?.optString("qhs", "qhs5") ?: "qhs5"
            qleaPriorityRow.isEnabled = !qleaBusy
            qleaQhsRow.isEnabled = !qleaBusy
            qleaTransportRow.isEnabled = !qleaBusy && (leDev != null || dev != null)
            qleaPriorityRow.summary = if (qleaBusy) getString(R.string.feature_working) else qleaPriorityLabel(lastQleaPriority)
            qleaQhsRow.summary = qleaQhsLabel(lastQleaQhs)
            qleaTransportRow.summary = when {
                leDev != null -> getString(R.string.qlea_transport_summary_le, leDev.optString("name").ifEmpty { leDev.optString("address") })
                dev != null -> getString(R.string.qlea_transport_summary_a2dp, dev.optString("name").ifEmpty { dev.optString("address") })
                else -> getString(R.string.qlea_transport_none)
            }
        }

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
            x.optBoolean("pending_apply") -> getString(R.string.feature_pending)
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
        val name = CodecLabels.name(requireContext(), dev.optInt("codec_type", -1), dev.optLong("codec_specific1"))
        val khz = CodecLabels.khz(dev.optInt("sample_rate_hz"))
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

    /** The encoder's level and bitrate now, locked or not. */
    private fun qualityText(h: JSONObject?, link: JSONObject?): String {
        if (h == null || (h.optJSONObject("device") == null && h.optJSONObject("qlea")?.optJSONObject("le_device") == null))
            return getString(R.string.quality_no_device)
        if (link == null) return getString(R.string.quality_reading)
        if (!link.optBoolean("active")) return getString(R.string.quality_idle)
        val q = h.optJSONObject("quality_lock")
        val lockHolds = q != null && q.optInt("level") > 0 && q.optString("graph") == "ok"
        val level = link.optIntOrNull("level")
        val levelText = when {
            level != null && link.optBoolean("lossless") -> getString(R.string.quality_level_lossless, level)
            level != null -> getString(R.string.quality_level, level)
            lockHolds -> getString(R.string.quality_level_locked, q!!.optInt("level"))
            else -> getString(R.string.quality_level_unknown)
        }
        val kbps = link.optLongOrNull("bitrate_bps")?.let { getString(R.string.kbps, it / 1000) }
        val qhs = link.optJSONObject("qlea")?.optIntOrNull("qhs_level")?.let { getString(R.string.link_qhs, it) }
        return listOfNotNull(levelText, kbps, qhs).joinToString(" · ")
    }

    /** RSSI and bitrate now, and their last 20 seconds as 10 Hz graphs. */
    private fun showLink(h: JSONObject?, link: JSONObject?, show: Boolean) {
        linkCategory.isVisible = show
        if (!show) return
        if (link == null) { linkNow.summary = getString(R.string.quality_reading); return }
        val active = link.optBoolean("active")
        val rssi = link.optIntOrNull("rssi_dbm")
        val q = h?.optJSONObject("quality_lock")
        val locked = q != null && q.optInt("level") > 0 && q.optString("graph") == "ok"
        val noRssi = if (locked) getString(R.string.link_no_rssi_locked) else getString(R.string.link_no_rssi)
        val qlea = link.optJSONObject("qlea")
        linkNow.summary = if (!active) getString(R.string.quality_idle) else if (qlea != null) qleaLinkText(link, qlea) else listOfNotNull(
            rssi?.let { getString(R.string.link_rssi, it) } ?: noRssi,
            link.optLongOrNull("bitrate_bps")?.let { getString(R.string.link_bitrate, it / 1000) },
            link.optLongOrNull("target_bps")?.let { getString(R.string.link_target, it / 1000) },
            link.optBooleanOrNull("wifi_24ghz")?.takeIf { it }?.let { getString(R.string.link_wifi) },
        ).joinToString("\n")
        val history = link.optJSONObject("history") ?: JSONObject()
        fun ints(k: String) = history.optJSONArray(k)?.let { a -> List(a.length()) { if (a.isNull(it)) null else a.getInt(it) } }.orEmpty()
        fun longs(k: String) = history.optJSONArray(k)?.let { a -> List(a.length()) { if (a.isNull(it)) null else a.getLong(it) } }.orEmpty()
        linkGraph.update { g ->
            g.rssiTitle = getString(R.string.link_graph_rssi)
            g.bitrateTitle = getString(R.string.link_graph_bitrate)
            g.rssi = ints("rssi_dbm")
            g.bitrate = longs("bitrate_kbps")
            g.target = longs("target_kbps")
            g.noRssi = noRssi
            g.lostTitle = getString(R.string.link_graph_lost)
            g.lost = if (qlea != null) history.optJSONArray("lost_per_s")?.let { a -> List(a.length()) { if (a.isNull(it)) null else a.getDouble(it) } }.orEmpty() else emptyList()
        }
    }

    /** aptX Adaptive LE: per-earbud RSSI, retransmits and losses from the controller's IMCL reports. */
    private fun qleaLinkText(link: JSONObject, q: JSONObject): String {
        val ears = q.optJSONArray("ears")
        fun ear(i: Int) = ears?.optJSONObject(i)
        fun pair(k: String, fmt: (Double) -> String): String? {
            val l = ear(0)?.takeIf { !it.isNull(k) }?.optDouble(k)
            val r = ear(1)?.takeIf { !it.isNull(k) }?.optDouble(k)
            if (l == null && r == null) return null
            return getString(R.string.link_ears, l?.let(fmt) ?: "–", r?.let(fmt) ?: "–")
        }
        val rssi = pair("rssi_dbm") { it.toInt().toString() }
        val retx = pair("retransmit_pct") { "%.1f".format(it) }
        val lost = pair("lost_per_s") { "%.1f".format(it) }
        val payload = q.optIntOrNull("payload_bytes")
        return listOfNotNull(
            rssi?.let { getString(R.string.link_rssi_ears, it) } ?: getString(R.string.link_no_rssi),
            link.optLongOrNull("bitrate_bps")?.let { b ->
                if (payload != null) getString(R.string.link_bitrate_payload, b / 1000, payload) else getString(R.string.link_bitrate, b / 1000)
            },
            retx?.let { getString(R.string.link_retransmit, it) },
            lost?.let { getString(R.string.link_lost, it, q.optLong("lost_total")) },
            link.optBooleanOrNull("wifi_24ghz")?.takeIf { it }?.let { getString(R.string.link_wifi) },
        ).joinToString("\n")
    }

    private fun JSONObject.optIntOrNull(k: String) = if (isNull(k)) null else (opt(k) as? Number)?.toInt()
    private fun JSONObject.optLongOrNull(k: String) = if (isNull(k)) null else (opt(k) as? Number)?.toLong()
    private fun JSONObject.optBooleanOrNull(k: String) = if (isNull(k)) null else opt(k) as? Boolean

    private fun modeName(mode: String) = getString(when (mode) {
        "hq96" -> R.string.level_hq96
        "hq48" -> R.string.level_hq48
        else -> R.string.level_lossless
    })

    private fun levelText(level: Int) =
        if (level == 0) getString(R.string.level_off) else getString(R.string.level_n, level)

    private fun setStatusNotification(enabled: Boolean) {
        notifyBusy = true
        notifySwitch.isEnabled = false
        io.execute {
            val res = runCatching { RootShell.shizukaJson("notify", if (enabled) "on" else "off") }
            main.post {
                notifyBusy = false
                if (!isAdded) return@post
                notifySwitch.isEnabled = true
                res.fold(
                    { notifySwitch.isChecked = it.optBoolean("status_notification", enabled) },
                    { Toasts.show(requireContext(), it.message ?: it.toString()) },
                )
            }
        }
    }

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

    /**
     * The helper takes one codec switch at a time: while one is pending the
     * row says where it is going and cannot be tapped; a switch that Android
     * did not apply is reported once.
     */
    private fun showSwitch(sw: JSONObject?, choices: List<Choice>) {
        val pending = sw?.optString("state") == "pending"
        mode.isEnabled = !pending
        if (sw == null) return
        val label = choices.firstOrNull {
            it.family == sw.optString("family") && (it.family != "adaptive" || it.codecMode == sw.optString("mode")) &&
                it.rate == sw.optInt("sample_rate_hz") && it.bits == sw.optInt("bits_per_sample")
        }?.label ?: "${sw.optString("family")} ${khz(sw.optInt("sample_rate_hz"))} kHz"
        if (pending) mode.summary = getString(R.string.mode_switching_to, label)
        val at = sw.optLong("requested_ms")
        if (sw.optString("state") == "failed" && at != reportedSwitch &&
            System.currentTimeMillis() - at < 60_000) {
            reportedSwitch = at
            Toasts.show(requireContext(), getString(R.string.mode_switch_failed, label))
        }
    }

    private fun khz(rate: Int) = CodecLabels.khz(rate)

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

    /** Applies every feature waiting since the phone started, with one Bluetooth/audio restart. */
    private fun applyAll() {
        applyBusy = true
        refresh()
        io.execute {
            val answer = runCatching { RootShell.shizukaJson("apply") }
            main.post {
                applyBusy = false
                if (!isAdded) return@post
                val message = answer.fold({ it.optString("message") }, { it.message ?: it.toString() })
                if (message.isNotEmpty()) Toasts.show(requireContext(), message)
                refresh()
            }
        }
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

    private fun qleaPriorityLabel(key: String) = getString(when (key) {
        "96k" -> R.string.qlea_priority_96k
        "lc3" -> R.string.qlea_priority_lc3
        else -> R.string.qlea_priority_48k
    })

    private fun qleaPriorityShort(key: String) = when (key) {
        "96k" -> "QLEA 96 kHz HQ"
        "lc3" -> "LC3"
        else -> "QLEA 48 kHz Lossless"
    }

    private fun qleaQhsLabel(key: String) = getString(when (key) {
        "qhs6_adaptive" -> R.string.qlea_qhs_6_adaptive
        "qhs4" -> R.string.qlea_qhs_4
        "qhs3" -> R.string.qlea_qhs_3
        else -> R.string.qlea_qhs_5
    })

    private fun pickQleaPriority() {
        val keys = listOf("48k", "96k", "lc3")
        val labels = keys.map { qleaPriorityLabel(it) }.toTypedArray()
        val current = keys.indexOf(lastQleaPriority).coerceAtLeast(0)
        var dialog: AlertDialog? = null
        dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.qlea_priority_title)
            .setSingleChoiceItems(labels, current) { _, which ->
                dialog?.dismiss()
                if (which == current) return@setSingleChoiceItems
                runQleaCmd("qlea", "priority", keys[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickQleaQhs() {
        val keys = listOf("qhs5", "qhs6_adaptive", "qhs4", "qhs3")
        val labels = keys.map { qleaQhsLabel(it) }.toTypedArray()
        val current = keys.indexOf(lastQleaQhs).coerceAtLeast(0)
        var dialog: AlertDialog? = null
        dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.qlea_qhs_title)
            .setSingleChoiceItems(labels, current) { _, which ->
                dialog?.dismiss()
                if (which == current) return@setSingleChoiceItems
                runQleaCmd("qlea", "qhs", keys[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickQleaTransport() {
        val addr = lastLeDevice?.optString("address")?.ifEmpty { null }
            ?: lastDevice?.optString("address")?.ifEmpty { null }
            ?: return
        val items = arrayOf(
            getString(R.string.qlea_transport_prefer_le),
            getString(R.string.qlea_transport_prefer_a2dp),
        )
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.qlea_transport_title)
            .setItems(items) { _, which ->
                runQleaCmd("qlea", "transport", if (which == 0) "le" else "a2dp", addr)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runQleaCmd(vararg args: String) {
        qleaBusy = true
        qleaPriorityRow.isEnabled = false
        qleaQhsRow.isEnabled = false
        qleaTransportRow.isEnabled = false
        io.execute {
            val answer = runCatching { RootShell.shizukaJson(*args) }
            main.post {
                qleaBusy = false
                if (!isAdded) return@post
                val msg = answer.fold({ it.optString("message") }, { it.message ?: it.toString() })
                if (msg.isNotEmpty()) Toasts.show(requireContext(), msg)
                refresh()
            }
        }
    }

    companion object {
        private const val POLL_MS = 2000L
    }
}
