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
import dev.shizuka.galaxy.core.stringOrNull
import dev.shizuka.galaxy.ui.StatusHub.Busy

/**
 * The main screen: what plays now and the way into each setting (design #10).
 * Settings themselves live one level down, one screen per subject, so this
 * screen stays a glance:
 * - Notices: only when something waits on the user (a trial to keep, features
 *   to apply) or nothing can work; they act in place.
 * - Status: the earbuds (tap: Bluetooth settings), then Codec, Quality and
 *   Signal, each showing its value now and opening its screen.
 * - Settings: Features (with how many are on) and the playback notification.
 * - About: the module, opening the diagnostics.
 */
internal class MainFragment : ShizukaFragment() {
    private lateinit var text: StatusText
    private lateinit var notices: NoticeSection
    private lateinit var statusCategory: PreferenceCategory
    private lateinit var device: Preference
    private lateinit var codecRow: Preference
    private lateinit var gameModeSwitch: SwitchPreferenceCompat
    private lateinit var qualityRow: Preference
    private lateinit var signalRow: Preference
    private lateinit var settingsCategory: PreferenceCategory
    private lateinit var featuresRow: Preference
    private lateinit var notifySwitch: SwitchPreferenceCompat
    private lateinit var moduleRow: Preference
    private var pendingNotify: Boolean? = null
    private var pendingNotifyUntil = 0L

    override fun build() {
        text = StatusText(requireContext())
        notices = NoticeSection(category(), problems = true)

        statusCategory = category(R.string.section_now)
        device = row(statusCategory, R.string.now_device) {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }.apply { setSummary(R.string.status_loading) }
        codecRow = link(statusCategory, R.string.screen_codec, Screen.CODEC).showsValue()
        gameModeSwitch = SwitchPreferenceCompat(preferenceManager.context).apply {
            setTitle(R.string.game_mode_title)
            setSummary(R.string.game_mode_summary)
            isPersistent = false
            isVisible = false
            setOnPreferenceChangeListener { _, value -> setGameMode(value as Boolean); false }
            statusCategory.addPreference(this)
        }
        qualityRow = link(statusCategory, R.string.screen_quality, Screen.QUALITY)
        signalRow = link(statusCategory, R.string.screen_signal, Screen.SIGNAL)
        for (p in listOf(codecRow, gameModeSwitch, qualityRow, signalRow)) p.isVisible = false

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

        moduleRow = link(category(R.string.section_about), R.string.now_helper, Screen.DIAGNOSTICS)
    }

    override fun showUnreachable() {
        setSubtitle(getString(R.string.status_no_root_short))
        notices.showUnreachable()
        statusCategory.isVisible = false
        featuresRow.isEnabled = false
        notifySwitch.isEnabled = false
        moduleRow.summary = getString(R.string.status_no_root_short)
    }

    override fun show(n: Now) {
        setSubtitle(if (n.running) text.playing(n) else getString(R.string.helper_stopped_short))
        notices.show(n)
        statusCategory.isVisible = true
        device.title = n.name ?: getString(R.string.now_device)
        device.summary = text.connection(n)

        val ts = n.transportSwitch
        val tsState = ts?.stringOrNull("state")
        val tsPending = tsState == "pending"
        val tsFailed = tsState == "failed"

        codecRow.isVisible = n.connected || tsPending || tsFailed
        qualityRow.isVisible = n.connected
        signalRow.isVisible = n.connected
        gameModeSwitch.isVisible = n.connected && n.leDev != null && n.qleaOn
        if (gameModeSwitch.isVisible) {
            StatusHub.rememberLeFormat(n.lePriority)
            val working = Busy.LE_PRIORITY in busy
            gameModeSwitch.isEnabled = n.running && !StatusHub.leBusy && !tsPending
            gameModeSwitch.isChecked = StatusHub.holdLeGameMode(n)
            gameModeSwitch.setSummary(if (working) R.string.le_codec_working else R.string.game_mode_summary)
        }
        val switchingLe = StatusHub.leBusy || tsPending
        if (codecRow.isVisible) {
            val sw = n.codecSwitch?.takeIf { it.stringOrNull("state") == "pending" }
            codecRow.summary = when {
                tsPending -> when (ts?.stringOrNull("target")) {
                    "le" -> getString(R.string.mode_switching_to, getString(R.string.connection_le))
                    "a2dp" -> getString(R.string.mode_switching_to, getString(R.string.connection_a2dp))
                    else -> getString(R.string.mode_switching)
                }
                sw != null -> getString(R.string.mode_switching_to, A2dpCodecs.targetLabel(requireContext(), sw))
                Busy.CODEC in busy || StatusHub.leBusy -> getString(R.string.mode_switching)
                tsFailed -> {
                    val err = ts?.stringOrNull("error")?.let { FeatureLabels.humanize(requireContext(), it) }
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

    private fun setGameMode(enabled: Boolean) {
        if (StatusHub.toggleLeGameMode(enabled)) {
            gameModeSwitch.isChecked = enabled
        }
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

    companion object {
        private const val OPTIMISTIC_HOLD_MS = 5000L
    }
}
