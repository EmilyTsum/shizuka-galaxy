// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import dev.oneuiproject.oneui.layout.ToolbarLayout
import dev.shizuka.galaxy.R

/** One [Screen] under the main one, with One UI's collapsing title and a back button. */
class SubActivity : AppCompatActivity(), SubtitleHost {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sub)
        val screenName = intent.getStringExtra(EXTRA_SCREEN)
        val screen = Screen.entries.firstOrNull { it.name == screenName } ?: Screen.CODEC
        toolbar().apply {
            setTitle(getString(screen.title))
            setNavigationButtonAsBack()
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.sub_fragment, screen.create()).commit()
        }
    }

    private fun toolbar() = findViewById<ToolbarLayout>(R.id.toolbar_layout)

    override fun setSubtitle(text: CharSequence?) = toolbar().setExpandedSubtitle(text)

    companion object {
        private const val EXTRA_SCREEN = "screen"

        internal fun open(context: Context, screen: Screen) =
            context.startActivity(Intent(context, SubActivity::class.java).putExtra(EXTRA_SCREEN, screen.name))
    }
}
