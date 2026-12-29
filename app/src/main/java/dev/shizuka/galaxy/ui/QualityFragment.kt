// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Handler
import android.os.Looper
import android.util.Xml
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import dev.oneuiproject.oneui.preference.SeekBarPreferencePro
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.QleaLatency
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.stringOrNull
import dev.shizuka.galaxy.ui.StatusHub.Busy
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

/**
 * The encoder's quality: what it does now, and how it is held.
 * - Now: level and bitrate, and over A2DP whether the lock really holds (design #10).
 * - A2DP: a level per mode for these earbuds on tick-marked sliders (Off, 1…5),
 *   the mode in use marked. With the quality lock feature off, one row turns it on.
 * - LE Audio: two choices backed by [QleaQuality]: adapt or lock, then
 *   the QHS ceiling/range (adapting) or the QHS level (locked).
 */
internal class QualityFragment : ShizukaFragment() {
    private lateinit var text: StatusText
    private lateinit var nowCategory: PreferenceCategory
    private lateinit var encoderRow: Preference
    private lateinit var lockStateRow: Preference

    private lateinit var a2dpCategory: PreferenceCategory
    private lateinit var lockOffRow: Preference
    private val levels = mutableMapOf<String, SeekBarPreferencePro>()
    private lateinit var a2dpFooter: FooterPreference

    private lateinit var leCategory: PreferenceCategory
    private lateinit var leMode: ChoicePreference
    private lateinit var leLevel: ChoicePreference
    private lateinit var leLatency: ChoicePreference
    private lateinit var leRestart: Preference
    private lateinit var leFooter: FooterPreference

    private lateinit var emptyCategory: PreferenceCategory

    private val main = Handler(Looper.getMainLooper())
    private var lockSettings = JSONObject()
    private var lockAddress: String? = null
    private var loadGen = 0
    private val modeGen = mutableMapOf<String, Int>()
    /** The Classic lock mode of what plays now ("hq96", "hq48", "lossless"), marked on its slider. */
    private var lockModeNow: String? = null

    override fun build() {
        text = StatusText(requireContext())
        nowCategory = category(R.string.section_quality_now)
        encoderRow = row(nowCategory, R.string.quality_encoder)
        lockStateRow = row(nowCategory, R.string.quality_lock_state)

        a2dpCategory = category(R.string.section_levels)
        lockOffRow = row(a2dpCategory, R.string.lock_off_title) {
            FeatureLabels.ALL.firstOrNull { it.key == "quality_lock" }?.let { askToggle(it, true) }
        }.showsValue().apply { setSummary(R.string.lock_off_summary) }
        for (mode in StatusText.LOCK_MODES) levels[mode] = levelBar().apply {
            setTitle(StatusText.lockModeTitle(mode))
            setOnPreferenceChangeListener { _, value -> setLevel(mode, value as Int) }
            a2dpCategory.addPreference(this)
        }
        a2dpFooter = footer(R.string.levels_footer)

        leCategory = category(R.string.section_levels_le)
        leMode = choice(leCategory, R.string.le_quality_mode) { mode ->
            if (StatusHub.leBusy) return@choice
            val cur = StatusHub.last
            val curCapped = cur?.leQuality?.cappedFor(cur.leLatency)
            val curMode = if (curCapped?.locked == true) "lock" else "auto"
            if (cur != null && mode == curMode) return@choice
            val target = if (mode == "lock") {
                val cand = StatusHub.lastLockLeQuality
                if (cur != null) cand.cappedFor(cur.leLatency) else cand
            } else {
                val cand = StatusHub.lastAutoLeQuality
                if (cur != null && cand.cappedFor(cur.leLatency).locked) QleaQuality.AUTO5 else cand
            }
            setLeQuality(target)
        }
        leLevel = choice(leCategory, R.string.le_quality_ceiling) { key ->
            if (StatusHub.leBusy) return@choice
            val parsed = QleaQuality.parse(key) ?: return@choice
            val cur = StatusHub.last
            if (cur != null && parsed == cur.leQuality) return@choice
            setLeQuality(parsed)
        }
        leLatency = choice(leCategory, R.string.le_latency_title) { key ->
            if (StatusHub.leBusy) return@choice
            QleaLatency.parse(key)?.let { setLeLatency(it) }
        }
        leRestart = row(leCategory, R.string.le_restart_title) {
            if (StatusHub.leBusy) return@row
            val app = requireContext().applicationContext
            StatusHub.restartLeStream { app.getString(R.string.le_restart_done) }
        }.apply { setSummary(R.string.le_restart_summary) }
        leFooter = footer(R.string.levels_footer_le)

        emptyCategory = category()
        row(emptyCategory, R.string.codec_none_title).setSummary(R.string.quality_none_summary)

        for (p in listOf(a2dpCategory, a2dpFooter, leCategory, leFooter, emptyCategory)) p.isVisible = false
    }

    /** A level slider with One UI's tick marks, which it reads only from XML attributes. */
    private fun levelBar(): SeekBarPreferencePro {
        resources.getXml(R.xml.level_bar).use { parser ->
            while (parser.next() != XmlPullParser.START_TAG) Unit
            return SeekBarPreferencePro(preferenceManager.context, Xml.asAttributeSet(parser)).apply { isPersistent = false }
        }
    }

    override fun onResume() {
        super.onResume()
        loadLevels()
    }

    override fun onDestroyView() {
        main.removeCallbacksAndMessages(null)
        super.onDestroyView()
    }

    override fun show(n: Now) {
        setSubtitle(n.name)
        val lockFeature = n.feature("quality_lock")
        val a2dp = n.dev != null && lockFeature?.optBoolean("available") == true
        val le = n.leDev != null && n.leUsesAptx
        nowCategory.isVisible = n.connected
        a2dpCategory.isVisible = n.running && a2dp
        a2dpFooter.isVisible = a2dpCategory.isVisible
        leCategory.isVisible = n.running && le
        leFooter.isVisible = leCategory.isVisible
        emptyCategory.isVisible = !n.connected

        encoderRow.summary = text.encoder(n)
        lockStateRow.isVisible = n.dev != null
        lockStateRow.summary = listOfNotNull(text.classicLock(n), text.lockCounts(n)?.takeIf { n.phase("quality_lock") != "off" })
            .joinToString("\n")
        if (a2dpCategory.isVisible) showLevels(n, lockFeature?.stringOrNull("phase") == "off")
        if (leCategory.isVisible) showLe(n)
    }

    // --- A2DP ---

    private fun showLevels(n: Now, lockOff: Boolean) {
        a2dpCategory.title = n.name?.let { getString(R.string.section_levels_for, it) } ?: getString(R.string.section_levels)
        lockOffRow.isVisible = lockOff
        lockOffRow.isEnabled = Busy.feature("quality_lock") !in busy
        levels.values.forEach { it.isVisible = !lockOff }
        if (lockOff) return
        lockModeNow = n.h?.optJSONObject("quality_lock")?.stringOrNull("mode")
        val address = n.dev?.stringOrNull("address")
        if (address != null && address != lockAddress) {
            lockAddress = address
            val saved = lockSettings.optJSONObject(address.uppercase(Locale.ROOT))
            for (mode in StatusText.LOCK_MODES) levels[mode]?.value = saved?.optInt(mode, 0) ?: 0
        }
        for (mode in StatusText.LOCK_MODES) levels[mode]?.let { it.summary = levelText(mode, it.value) }
    }

    private fun levelText(mode: String, level: Int): String {
        val text = if (level == 0) getString(R.string.level_off) else getString(R.string.level_n, level)
        return if (mode == lockModeNow) getString(R.string.level_in_use, text) else text
    }

    private fun loadLevels() {
        val gen = ++loadGen
        StatusHub.background {
            val settings = runCatching { ShizukaClient.readClassicLocks() }.getOrNull() ?: return@background
            main.post {
                if (gen != loadGen || !isAdded || view == null) return@post
                lockSettings = settings.optJSONObject("quality_lock") ?: JSONObject()
                lockAddress = null // re-apply slider positions on the next frame
                StatusHub.redraw()
            }
        }
    }

    private fun setLevel(mode: String, level: Int): Boolean {
        val address = lockAddress ?: return false
        val gen = (modeGen[mode] ?: 0) + 1
        modeGen[mode] = gen
        val normKey = address.uppercase(Locale.ROOT)
        val prevLevel = lockSettings.optJSONObject(normKey)?.optInt(mode, 0) ?: 0
        levels[mode]?.summary = levelText(mode, level)
        val app = requireContext().applicationContext
        StatusHub.background {
            val result = runCatching { ShizukaClient.setClassicLock(address, mode, level) }
            main.post {
                val answer = result.getOrNull()
                if (answer != null) {
                    if (gen == modeGen[mode]) {
                        val savedAll = answer.optJSONObject("quality_lock")
                        if (savedAll != null) {
                            lockSettings = savedAll
                        } else {
                            val respAddr = (answer.stringOrNull("address") ?: normKey).uppercase(Locale.ROOT)
                            val respMode = answer.stringOrNull("mode") ?: mode
                            val respLevel = answer.optInt("level", level)
                            val perDev = lockSettings.optJSONObject(respAddr)
                                ?: JSONObject().also { lockSettings.put(respAddr, it) }
                            if (respLevel == 0) perDev.remove(respMode) else perDev.put(respMode, respLevel)
                        }
                        if (isAdded && view != null && lockAddress.equals(address, ignoreCase = true)) {
                            val applied = lockSettings.optJSONObject(normKey)?.optInt(mode, level) ?: level
                            levels[mode]?.summary = levelText(mode, applied)
                        }
                    }
                } else {
                    Toasts.show(app, R.string.level_failed)
                    if (gen == modeGen[mode] && isAdded && view != null && lockAddress.equals(address, ignoreCase = true)) {
                        levels[mode]?.let { bar ->
                            bar.value = prevLevel
                            bar.summary = levelText(mode, prevLevel)
                        }
                    }
                }
            }
        }
        return true
    }

    // --- LE Audio ---

    private fun showLe(n: Now) {
        val allowQhs6 = n.leLatency.allowsQhs6
        val quality = n.leQuality.cappedFor(n.leLatency)
        val capped = quality != n.leQuality
        val locked = quality.locked
        StatusHub.rememberLeQuality(n.leQuality)
        val enabled = n.running && !StatusHub.leBusy
        val working = Busy.LE_QUALITY in busy
        leMode.isEnabled = enabled
        leMode.offer(
            listOf("auto" to getString(R.string.le_quality_auto), "lock" to getString(R.string.le_quality_lock)),
            if (locked) "lock" else "auto",
            summary = if (working) getString(R.string.mode_switching) else null,
        )
        leLevel.isEnabled = enabled
        leLevel.setTitle(if (locked) R.string.le_quality_level else R.string.le_quality_ceiling)
        val is96k = n.lePriorityEnum == QleaPriority.HQ_96
        val levelChoices = if (locked) {
            val opts = if (is96k) {
                listOf(
                    QleaQuality.LOCK6 to R.string.le_qhs6_lock_96k,
                    QleaQuality.LOCK5 to R.string.le_qhs5_lock_96k,
                    QleaQuality.LOCK4 to R.string.le_qhs4_lock_96k,
                    QleaQuality.LOCK3 to R.string.le_qhs3_lock_96k,
                )
            } else {
                listOf(
                    QleaQuality.LOCK6 to R.string.le_qhs6_lock,
                    QleaQuality.LOCK5 to R.string.le_qhs5_lock,
                    QleaQuality.LOCK4 to R.string.le_qhs4_lock,
                    QleaQuality.LOCK3 to R.string.le_qhs3_lock,
                )
            }
            opts.filter { allowQhs6 || !it.first.usesQhs6 }.map { it.first.key to getString(it.second) }
        } else {
            listOf(
                QleaQuality.AUTO56 to R.string.le_qhs56_auto,
                QleaQuality.AUTO5 to R.string.le_qhs5_auto,
                QleaQuality.AUTO6 to R.string.le_qhs6_auto,
            ).filter { allowQhs6 || !it.first.usesQhs6 }.map { it.first.key to getString(it.second) }
        }
        val levelSummary = when {
            working -> getString(R.string.mode_switching)
            capped -> {
                val effLabel = levelChoices.firstOrNull { it.first == quality.key }?.second ?: quality.key
                getString(R.string.le_quality_capped_summary, effLabel)
            }
            !locked && quality.minQhs == 4 -> getString(R.string.le_qhs4_start_summary)
            else -> null
        }
        leLevel.offer(levelChoices, quality.key, summary = levelSummary)
        val latencyWorking = Busy.LE_LATENCY in busy
        leLatency.isEnabled = enabled
        leLatency.offer(
            listOf(
                QleaLatency.HIGH.key to getString(R.string.le_latency_high),
                QleaLatency.NORMAL.key to getString(R.string.le_latency_normal),
                QleaLatency.BALANCED.key to getString(R.string.le_latency_balanced),
                QleaLatency.LOW.key to getString(R.string.le_latency_low),
                QleaLatency.ULTRA.key to getString(R.string.le_latency_ultra),
            ),
            n.leLatency.key,
            summary = if (latencyWorking) getString(R.string.mode_switching) else null,
        )
        val restartWorking = Busy.LE_RESTART in busy
        leRestart.isEnabled = enabled && n.streaming
        leRestart.setSummary(
            when {
                restartWorking -> R.string.mode_switching
                !n.streaming -> R.string.le_restart_idle
                else -> R.string.le_restart_summary
            },
        )
    }

    private fun setLeQuality(quality: QleaQuality) {
        val app = requireContext().applicationContext
        StatusHub.setLeQuality(quality) { answer ->
            val appliedNow = if (answer.has("applied_now")) {
                answer.optBoolean("applied_now")
            } else {
                answer.stringOrNull("message")?.contains("applied now") == true
            }
            app.getString(if (appliedNow) R.string.le_quality_applied else R.string.le_quality_next)
        }
    }

    private fun setLeLatency(latency: QleaLatency) {
        val app = requireContext().applicationContext
        StatusHub.setLeLatency(latency) { answer ->
            val appliedNow = if (answer.has("applied_now")) {
                answer.optBoolean("applied_now")
            } else {
                answer.stringOrNull("message")?.contains("applied now") == true
            }
            app.getString(if (appliedNow) R.string.le_quality_applied else R.string.le_quality_next)
        }
    }
}
