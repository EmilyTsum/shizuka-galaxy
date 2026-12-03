// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import dev.oneuiproject.oneui.layout.ToolbarLayout
import dev.shizuka.galaxy.R

/** The main screen ([MainFragment]) in a One UI collapsing toolbar; the rest open in [SubActivity]. */
class MainActivity : AppCompatActivity(), SubtitleHost {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
    }

    /** The line under the big title: what is playing, or why nothing works. */
    override fun setSubtitle(text: CharSequence?) {
        findViewById<ToolbarLayout>(R.id.toolbar_layout).setExpandedSubtitle(text)
    }
}
