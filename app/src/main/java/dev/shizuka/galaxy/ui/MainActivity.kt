// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.ModuleStatus
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusText = findViewById(R.id.status_text)
    }

    override fun onResume() {
        super.onResume()
        statusText.setText(R.string.status_loading)
        Thread {
            val text = runCatching { describe(RootShell.shizukaJson("status")) }
                .getOrElse { getString(R.string.status_no_root) }
            runOnUiThread { statusText.text = text }
        }.start()
    }

    private fun describe(json: JSONObject): String {
        val s = ModuleStatus.fromJson(json)
        return buildString {
            appendLine(getString(R.string.status_module, s.moduleVersion ?: getString(R.string.status_not_installed)))
            appendLine(getString(if (s.helperRunning) R.string.status_helper_running else R.string.status_helper_stopped))
            if (s.oldModulePresent) appendLine(getString(R.string.status_old_module))
        }.trimEnd()
    }
}
