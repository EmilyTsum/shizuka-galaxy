// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.stringOrNull
import dev.shizuka.galaxy.ui.StatusHub.Busy

/**
 * The main screen: what plays now and the way into each setting (design #10).
 * Settings themselves live one level down, one screen per subject, so this
 * screen stays a glance:
 * - Notices: only when something waits on the user (a trial to keep, features
 *   to apply) or nothing can work; they act in place.
 * - Status: the earbuds (tap: Bluetooth settings), then Codec, 1-tap LE Audio
 *   mode (48 kHz Lossless, 96 kHz HQ, aptX Low Latency ~29 ms, LC3 Game),
 *   Quality, and Signal.
 * - Settings: Features (with how many are on) and the playback notification.
 * - About: the module, opening the diagnostics.
 */
internal class MainFragment : ShizukaFragment() {
    private lateinit var text: StatusText
    private lateinit var notices: NoticeSection
    private lateinit var statusCategory: PreferenceCategory
    private lateinit var device: Preference
    private lateinit var codecRow: Preference
    private lateinit var leModeChoice: ChoicePreference
    private lateinit var qualityRow: Preference
    private lateinit var signalRow: Preference
    private lateinit var settingsCategory: PreferenceCategory
    private lateinit var featuresRow: Preference
    private lateinit var notifySwitch: SwitchPreferenceCompat
    private lateinit var autoLosslessSwitch: SwitchPreferenceCompat
    private lateinit var moduleRow: Preference
    private var pendingNotify: Boolean? = null
    private var pendingNotifyUntil = 0L
    private var pendingAutoLossless: Boolean? = null
    private var pendingAutoLosslessUntil = 0L

    override fun build() {
        text = StatusText(requireContext())
        notices = NoticeSection(category(), problems = true)

        statusCategory = category(R.string.section_now)
        device = row(statusCategory, R.string.now_device) {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }.apply { setSummary(R.string.status_loading) }
        codecRow = link(statusCategory, R.string.screen_codec, Screen.CODEC).showsValue()
        leModeChoice = choice(statusCategory, R.string.le_mode_title) { key ->
            if (Busy.LE_PRIORITY in busy) return@choice
            QleaPriority.parse(key)?.let { StatusHub.setLePriority(it) }
        }
        qualityRow = link(statusCategory, R.string.screen_quality, Screen.QUALITY)
        signalRow = link(statusCategory, R.string.screen_signal, Screen.SIGNAL)
        for (p in listOf(codecRow, leModeChoice, qualityRow, signalRow)) p.isVisible = false

        settingsCategory = category(R.string.section_settings)
        featuresRow = link(settingsCategory, R.string.screen_features, Screen.FEATURES)
        notifySwitch = SwitchPreferenceCompat(preferenceManager.context).apply {
            setTitle(R.string.status_notify_title)
            setSummary(R.string.status_notify_summary)
            isPersistent = false
            isEnabled = false
            setOnPreferenceChangeListener { _, value -> setStatusNotification(value as Boolean); false }
            settingsCategory.addPreference(this)
        }
        autoLosslessSwitch = SwitchPreferenceCompat(preferenceManager.context).apply {
            setTitle(R.string.auto_lossless_title)
            setSummary(R.string.auto_lossless_summary)
            isPersistent = false
            isEnabled = false
            setOnPreferenceChangeListener { _, value -> setAutoLossless(value as Boolean); false }
            settingsCategory.addPreference(this)
        }

        moduleRow = link(category(R.string.section_about), R.string.now_helper, Screen.DIAGNOSTICS)
    }

    override fun showUnreachable() {
        setSubtitle(getString(R.string.status_no_root_short))
        notices.showUnreachable()
        statusCategory.isVisible = false
        featuresRow.isEnabled = false
        notifySwitch.isEnabled = false
        autoLosslessSwitch.isEnabled = false
        moduleRow.summary = getString(R.string.status_no_root_short)
    }

    override fun show(n: Now) {
        setSubtitle(if (n.running) text.playing(n) else getString(R.string.helper_stopped_short))
        notices.show(n)
        statusCategory.isVisible = true
        device.title = n.name ?: getString(R.string.now_device)
        device.summary = text.connection(n)

        val ts = n.transportSwitchState
        val tsPending = ts?.isPending == true
        val tsFailed = ts?.isFailed == true
        val switchingLe = StatusHub.leBusy || tsPending

        codecRow.isVisible = n.connected || tsPending || tsFailed
        leModeChoice.isVisible = n.connected && n.leDev != null && n.qleaOn
        qualityRow.isVisible = n.connected
        signalRow.isVisible = n.connected

        if (leModeChoice.isVisible) {
            StatusHub.rememberLeFormat(n.lePriority)
            val working = Busy.LE_PRIORITY in busy
            leModeChoice.isEnabled = n.running && !switchingLe
            val primaryModes = listOf(
                QleaPriority.LOSSLESS_48,
                QleaPriority.HQ_96,
                QleaPriority.LC3_LL,
            )
            val modes = if (n.lePriorityEnum == QleaPriority.LC3) primaryModes + QleaPriority.LC3 else primaryModes
            leModeChoice.offer(
                modes.map { it.key to text.leModeLabel(it) },
                n.lePriorityEnum.key,
                summary = if (working) getString(R.string.le_codec_working) else null,
            )
        }
        if (codecRow.isVisible) {
            val sw = n.codecSwitch?.takeIf { it.stringOrNull("state") == "pending" }
            codecRow.summary = when {
                tsPending -> when (ts?.target) {
                    "le" -> getString(R.string.mode_switching_to, getString(R.string.connection_le))
                    "a2dp" -> getString(R.string.mode_switching_to, getString(R.string.connection_a2dp))
                    else -> getString(R.string.mode_switching)
                }
                sw != null -> getString(R.string.mode_switching_to, A2dpCodecs.targetLabel(requireContext(), sw))
                Busy.CODEC in busy || StatusHub.leBusy -> getString(R.string.mode_switching)
                tsFailed -> {
                    val err = ts?.error?.let { FeatureLabels.humanize(requireContext(), it) }
                    if (err != null) getString(R.string.transport_switch_failed, err)
                    else getString(R.string.transport_switch_failed_generic)
                }
                else -> text.playing(n)
            }
        }
        if (n.connected) {
            qualityRow.summary = if (switchingLe) {
                getString(R.string.mode_switching)
            } else {
                listOfNotNull(
                    text.encoder(n),
                    if (n.dev != null) getString(R.string.quality_lock_line, text.classicLock(n)) else null,
                ).joinToString("\n")
            }
            signalRow.summary = if (switchingLe) getString(R.string.mode_switching) else text.linkShort(n)
        }

        featuresRow.isEnabled = true
        featuresRow.summary = featuresText(n)
        moduleRow.summary = getString(if (n.running) R.string.helper_running else R.string.helper_stopped,
            n.moduleVersion ?: getString(R.string.status_not_installed))
        val notifyBusy = Busy.NOTIFY in busy
        notifySwitch.isEnabled = n.running && !notifyBusy
        val actualNotify = n.h?.optBoolean("status_notification") == true
        val nowMs = SystemClock.elapsedRealtime()
        if (pendingNotify != null && (actualNotify == pendingNotify || (!notifyBusy && nowMs >= pendingNotifyUntil))) {
            pendingNotify = null
        }
        if (!notifyBusy) notifySwitch.isChecked = pendingNotify ?: actualNotify
        val autoBusy = Busy.CODEC_AUTO in busy
        autoLosslessSwitch.isEnabled = n.running && !autoBusy
        val actualAuto = n.h?.optBoolean("auto_lossless") == true
        if (pendingAutoLossless != null && (actualAuto == pendingAutoLossless || (!autoBusy && nowMs >= pendingAutoLosslessUntil))) {
            pendingAutoLossless = null
        }
        if (!autoBusy) autoLosslessSwitch.isChecked = pendingAutoLossless ?: actualAuto
    }

    /** How many features are on, and any that wait on the user. */
    private fun featuresText(n: Now): String {
        val on = FeatureLabels.ALL.count { n.phase(it.key) != "off" }
        val trial = FeatureLabels.ALL.filter { n.phase(it.key) == "trial" }
        val waiting = FeatureLabels.ALL.filter { n.feature(it.key)?.optBoolean("pending_apply") == true }
        return listOfNotNull(
            getString(R.string.features_on_count, on, FeatureLabels.ALL.size),
            trial.takeIf { it.isNotEmpty() }?.let { l -> getString(R.string.features_trial, l.joinToString(" / ") { getString(it.title) }) },
            waiting.takeIf { it.isNotEmpty() }?.let { l -> getString(R.string.features_waiting, l.joinToString(" / ") { getString(it.title) }) },
        ).joinToString(" · ")
    }

    private fun setStatusNotification(enabled: Boolean) {
        if (enabled) {
            val nm = requireContext().getSystemService(NotificationManager::class.java)
            if (!nm.areNotificationsEnabled()) {
                notifySwitch.isChecked = false
                Toasts.show(requireContext(), R.string.status_notify_disabled)
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().packageName),
                    )
                }
                return
            }
        }
        pendingNotify = enabled
        pendingNotifyUntil = SystemClock.elapsedRealtime() + OPTIMISTIC_HOLD_MS
        notifySwitch.isChecked = enabled
        StatusHub.request(Busy.NOTIFY, "notify", if (enabled) "on" else "off", onError = { pendingNotify = null }) {
            StatusHub.refresh()
            null
        }
    }

    private fun setAutoLossless(enabled: Boolean) {
        pendingAutoLossless = enabled
        pendingAutoLosslessUntil = SystemClock.elapsedRealtime() + OPTIMISTIC_HOLD_MS
        autoLosslessSwitch.isChecked = enabled
        StatusHub.request(Busy.CODEC_AUTO, "codec", "auto", if (enabled) "on" else "off", onError = { pendingAutoLossless = null }) {
            StatusHub.refresh()
            null
        }
    }

    companion object {
        private const val OPTIMISTIC_HOLD_MS = 5000L
    }
}
