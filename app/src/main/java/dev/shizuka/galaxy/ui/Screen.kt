// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import androidx.fragment.app.Fragment
import dev.shizuka.galaxy.R

/** The screens under the main one, each opened in [SubActivity]. */
internal enum class Screen(val title: Int, val create: () -> Fragment) {
    CODEC(R.string.screen_codec, ::CodecFragment),
    QUALITY(R.string.screen_quality, ::QualityFragment),
    SIGNAL(R.string.screen_signal, ::SignalFragment),
    FEATURES(R.string.screen_features, ::FeaturesFragment),
    DIAGNOSTICS(R.string.screen_diagnostics, ::DiagnosticsFragment),
}

/** An activity whose big title has a line under it (what plays, or the earbuds). */
internal interface SubtitleHost {
    fun setSubtitle(text: CharSequence?)
}
