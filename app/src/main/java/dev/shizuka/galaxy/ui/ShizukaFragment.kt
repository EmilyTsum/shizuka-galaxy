// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.View
import androidx.annotation.AttrRes
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.stringOrNull
import dev.shizuka.galaxy.ui.StatusHub.Busy

/**
 * A screen of the app: One UI cards fed by [StatusHub]. Subclasses build
 * their rows in [build] and update them in [show], called for every status
 * frame while the screen is visible (10 Hz while streaming, so only changed
 * values redraw).
 */
internal abstract class ShizukaFragment : PreferenceFragmentCompat(), StatusHub.Listener {
    protected val busy get() = StatusHub.busy
    protected val now: Now? get() = StatusHub.last

    abstract fun build()
    abstract fun show(n: Now)
    /** The module cannot be reached; the main screen explains, the others keep their last state. */
    open fun showUnreachable() {}

    final override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(preferenceManager.context)
        build()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // One UI cards: rows on the card colour, rounded against the window's grey.
        view.setBackgroundColor(requireContext().getColor(dev.oneuiproject.oneui.design.R.color.oui_background_color))
    }

    override fun onResume() {
        super.onResume()
        lastDrawKey = null
        StatusHub.subscribe(requireContext(), this)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(flushFrame)
        pendingFrame = null
        StatusHub.unsubscribe(this)
    }

    override fun onDestroyView() {
        uiHandler.removeCallbacks(flushFrame)
        pendingFrame = null
        subtitle = null
        subtitleSet = false
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroyView()
    }

    /** True only for screens that render 10 Hz live graphs; other screens throttle steady frames to 2 Hz. */
    protected open val highRefreshRate: Boolean get() = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private var lastDrawMs = 0L
    private var lastDrawKey: String? = null
    private var pendingFrame: Now? = null
    private var activeDialog: AlertDialog? = null
    private val flushFrame = Runnable {
        val frame = pendingFrame ?: return@Runnable
        pendingFrame = null
        if (!isAdded) return@Runnable
        lastDrawMs = SystemClock.elapsedRealtime()
        show(frame)
    }

    final override fun onStatus(now: Now?) {
        if (!isAdded) return
        if (now == null) {
            uiHandler.removeCallbacks(flushFrame)
            pendingFrame = null
            lastDrawKey = null
            showUnreachable()
            return
        }
        if (!highRefreshRate) {
            val featuresKey = now.h?.optJSONObject("features")?.let { fs ->
                fs.keys().asSequence().sorted().joinToString(",") { k ->
                    val f = fs.optJSONObject(k)
                    "$k:${f?.stringOrNull("phase")}:${f?.optBoolean("available")}:${f?.optBoolean("pending_apply")}:${f?.optLong("trial_remaining_s")}"
                }
            }
            val ql = now.h?.optJSONObject("quality_lock")
            val key = "${now.running}|${now.address}|${now.streaming}|${now.qleaOn}|${now.lePriorityEnum}|${now.leQuality}|${now.leLatency}|" +
                "${now.dev?.optInt("codec_type")}|${now.dev?.optInt("sample_rate_hz")}|" +
                "${now.dev?.optInt("bits_per_sample")}|${now.dev?.optLong("codec_specific1")}|" +
                "${now.linkState?.lossless}|${now.linkState?.level}|${now.linkError}|" +
                "${ql?.stringOrNull("graph")}|${ql?.stringOrNull("mode")}|${ql?.optInt("level")}|" +
                "${now.codecSwitch?.stringOrNull("state")}|${now.codecSettling}|${now.recovering}|" +
                "${now.transportSwitchState?.phase}|${now.h?.optBoolean("status_notification")}|${now.h?.optBoolean("auto_lossless")}|" +
                "$featuresKey|${busy.size}|${busy.hashCode()}"
            val t = SystemClock.elapsedRealtime()
            val elapsed = t - lastDrawMs
            if (key == lastDrawKey && elapsed < 500L) {
                pendingFrame = now
                uiHandler.removeCallbacks(flushFrame)
                uiHandler.postDelayed(flushFrame, (500L - elapsed).coerceAtLeast(1L))
                return
            }
            uiHandler.removeCallbacks(flushFrame)
            pendingFrame = null
            lastDrawKey = key
            lastDrawMs = t
        }
        show(now)
    }

    /** The subtitle last set, so a status frame (10 Hz) does not re-lay out the title bar for the same text. */
    private var subtitle: String? = null
    private var subtitleSet = false

    protected fun setSubtitle(text: CharSequence?) {
        val s = text?.toString()
        if (subtitleSet && s == subtitle) return
        subtitle = s
        subtitleSet = true
        (activity as? SubtitleHost)?.setSubtitle(text)
    }

    // --- Building rows ---

    protected fun category(title: Int = 0, parent: PreferenceGroup = preferenceScreen) =
        PreferenceCategory(preferenceManager.context).apply {
            if (title != 0) setTitle(title)
            isPersistent = false
            parent.addPreference(this)
        }

    // Selectable even without an action: One UI greys out rows that are not.
    protected fun row(parent: PreferenceGroup, title: Int, onClick: (() -> Unit)? = null) =
        Preference(preferenceManager.context).apply {
            if (title != 0) setTitle(title)
            isPersistent = false
            onClick?.let { action -> setOnPreferenceClickListener { action(); true } }
            parent.addPreference(this)
        }

    /** A row that opens [screen]. */
    protected fun link(parent: PreferenceGroup, title: Int, screen: Screen) =
        row(parent, title) { SubActivity.open(requireContext(), screen) }

    /** A row whose value is picked from a pop-up list. */
    protected fun choice(parent: PreferenceGroup, title: Int, onPick: (String) -> Unit) =
        ChoicePreference(preferenceManager.context, onPick).apply {
            setTitle(title)
            parent.addPreference(this)
        }

    /** Grey text between the cards, under the section before it. */
    protected fun footer(text: Int = 0) = FooterPreference(preferenceManager.context).also {
        if (text != 0) it.setTitle(text)
        preferenceScreen.addPreference(it)
    }

    /** A row whose summary is a value the user picks: in the accent colour, as One UI shows choices. */
    protected fun Preference.showsValue() = apply { seslSetSummaryColor(ChoicePreference.valueColors(requireContext())) }

    private fun trackDialog(dialog: AlertDialog): AlertDialog {
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        return dialog
    }

    // --- Features ---

    protected fun askToggle(f: FeatureLabels.Feature, on: Boolean) {
        val title = getString(f.title)
        val app = requireContext().applicationContext // the answer may come after this screen is gone
        // Only a payload this phone has not kept before runs as a trial.
        val trial = on && now?.feature(f.key)?.optBoolean("confirmed_before") != true
        trackDialog(
            AlertDialog.Builder(requireContext())
                .setTitle(getString(if (on) R.string.toggle_on_title else R.string.toggle_off_title, title))
                .setMessage(when {
                    !on -> R.string.toggle_off_message
                    trial -> R.string.toggle_on_trial_message
                    else -> R.string.toggle_on_message
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(if (on) R.string.toggle_on else R.string.toggle_off) { _, _ ->
                    StatusHub.request(Busy.feature(f.key), "feature", f.key, if (on) "on" else "off") { answer ->
                        when {
                            !on -> app.getString(R.string.feature_off_done, title)
                            answer.stringOrNull("message")?.contains("trial") == true -> app.getString(R.string.feature_trial_started, title)
                            else -> app.getString(R.string.feature_on_done, title)
                        }
                    }
                }
                .show(),
        )
    }

    protected fun timeText(ms: Long): String = DateUtils.formatDateTime(requireContext(), ms,
        DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(ms)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)

    // --- Dialogs ---

    /** One entry of a single-choice dialog, with an optional second line. */
    protected class Option<T>(val value: T, val label: String, val note: String? = null)

    /** A single-choice dialog with [current] checked; picking it again does nothing unless [reselect]. */
    protected fun <T> pick(title: Int, options: List<Option<T>>, current: T?, reselect: Boolean = false, onPick: (T) -> Unit) {
        if (options.isEmpty()) return
        val checked = options.indexOfFirst { it.value == current }
        val items = options.map { twoLines(it.label, it.note) }.toTypedArray<CharSequence>()
        var dialog: AlertDialog? = null
        dialog = trackDialog(
            AlertDialog.Builder(requireContext())
                .setTitle(title)
                .setSingleChoiceItems(items, checked) { _, which ->
                    dialog?.dismiss()
                    if (which != checked || reselect) onPick(options[which].value)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show(),
        )
    }

    /** [label] with [note] under it, smaller and in the secondary text colour. */
    private fun twoLines(label: String, note: String?): CharSequence {
        if (note == null) return label
        val color = requireContext().themeColor(android.R.attr.textColorSecondary)
        return SpannableStringBuilder(label).append('\n').apply {
            val start = length
            append(note)
            setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}

internal fun Context.themeColor(@AttrRes attr: Int): Int {
    val tv = TypedValue()
    theme.resolveAttribute(attr, tv, true)
    return if (tv.resourceId != 0) getColor(tv.resourceId) else tv.data
}
