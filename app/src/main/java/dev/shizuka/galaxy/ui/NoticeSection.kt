// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import androidx.preference.PreferenceCategory
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.ui.StatusHub.Busy

/**
 * The cards at the top of a screen for what needs the user now, most urgent
 * first: why nothing works (only on the main screen), a trial running out
 * (keep or undo in place), and features waiting to be applied after a reboot.
 * The Features screen shows them too, so a trial started there can be kept
 * without going back.
 */
internal class NoticeSection(private val category: PreferenceCategory, problems: Boolean) {
    private val ctx = category.context
    private val noRoot = if (problems) notice(R.string.notice_no_root_title, R.string.notice_no_root_text, error = true) else null
    private val helper = if (problems) notice(R.string.notice_helper_title, R.string.notice_helper_text, error = true) else null
    private val oldModule = if (problems) notice(R.string.notice_old_module_title, R.string.notice_old_module_text, error = true) else null
    // A trial runs out in minutes, so it comes before the rest.
    private val trials = FeatureLabels.ALL.associate { f ->
        f.key to notice(0, 0).apply {
            title = ctx.getString(R.string.trial_title, ctx.getString(f.title))
            buttons = listOf(
                NoticePreference.Button(ctx.getString(R.string.trial_rollback)) { endTrial(f, keep = false) },
                NoticePreference.Button(ctx.getString(R.string.trial_keep), primary = true) { endTrial(f, keep = true) },
            )
        }
    }
    // After a reboot, features that are on wait here to be applied together.
    private val applyNotice: NoticePreference = notice(R.string.notice_apply_title, 0).apply {
        val app = ctx.applicationContext
        buttons = listOf(NoticePreference.Button(ctx.getString(R.string.apply_button), primary = true) {
            StatusHub.request(Busy.APPLY, "apply") { app.getString(R.string.apply_done) }
        })
    }

    init {
        category.isVisible = false
    }

    private fun notice(title: Int, text: Int, error: Boolean = false) = NoticePreference(ctx).apply {
        if (title != 0) setTitle(title)
        if (text != 0) setSummary(text)
        this.error = error
        isVisible = false
        category.addPreference(this)
    }

    private fun endTrial(f: FeatureLabels.Feature, keep: Boolean) {
        val app = ctx.applicationContext
        val title = app.getString(f.title)
        if (keep) StatusHub.request(Busy.feature(f.key), "trial", "confirm", f.key) { app.getString(R.string.trial_confirmed, title) }
        else StatusHub.request(Busy.feature(f.key), "trial", "rollback", f.key) { app.getString(R.string.trial_rolled_back, title) }
    }

    fun showUnreachable() {
        listOfNotNull(helper, oldModule, applyNotice).plus(trials.values).forEach { it.isVisible = false }
        noRoot?.isVisible = true
        category.isVisible = noRoot != null
    }

    fun show(n: Now) {
        var anyVisible = false
        noRoot?.let { if (it.isVisible) it.isVisible = false }
        helper?.let {
            val v = !n.running
            if (it.isVisible != v) it.isVisible = v
            if (v) anyVisible = true
        }
        oldModule?.let {
            val v = n.oldModule
            if (it.isVisible != v) it.isVisible = v
            if (v) anyVisible = true
        }
        var waiting: MutableList<FeatureLabels.Feature>? = null
        for (f in FeatureLabels.ALL) {
            val x = n.feature(f.key)
            if (x?.optBoolean("pending_apply") == true) {
                if (waiting == null) waiting = ArrayList(FeatureLabels.ALL.size)
                waiting.add(f)
            }
            val notice = trials.getValue(f.key)
            val showTrial = n.running && x?.optString("phase") == "trial"
            if (notice.isVisible != showTrial) notice.isVisible = showTrial
            if (!showTrial) continue
            anyVisible = true
            val left = x!!.optLong("trial_remaining_s")
            val working = Busy.feature(f.key) in StatusHub.busy
            val nextSummary = if (working) ctx.getString(R.string.feature_working)
                else ctx.getString(R.string.trial_notice_text, left / 60, left % 60)
            if (notice.summary != nextSummary) notice.summary = nextSummary
            if (notice.buttonsEnabled != !working) notice.buttonsEnabled = !working
        }
        val applyBusy = Busy.APPLY in StatusHub.busy
        val showApply = n.running && (waiting != null || applyBusy)
        if (applyNotice.isVisible != showApply) applyNotice.isVisible = showApply
        if (showApply) {
            anyVisible = true
            if (applyNotice.buttonsEnabled != !applyBusy) applyNotice.buttonsEnabled = !applyBusy
            val nextSummary = if (applyBusy) ctx.getString(R.string.feature_working)
                else ctx.getString(R.string.notice_apply_text, waiting.orEmpty().joinToString(" / ") { ctx.getString(it.title) })
            if (applyNotice.summary != nextSummary) applyNotice.summary = nextSummary
        }
        if (category.isVisible != anyVisible) category.isVisible = anyVisible
    }
}
