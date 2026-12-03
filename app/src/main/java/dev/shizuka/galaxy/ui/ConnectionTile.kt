// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import dev.shizuka.galaxy.R
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Quick settings tile (design #4): LE Audio on or off for the connected Dual Mode
 * earbuds, that is aptX Adaptive LE over LE Audio, or aptX Adaptive / Lossless over
 * A2DP. The subtitle says what the earbuds use now. Reads and switches through the
 * CLI as root, like the app.
 */
class ConnectionTile : TileService() {
    private class State(val address: String, val le: Boolean, val codec: String)

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var last: State? = null
    private var switching = false

    override fun onStartListening() {
        if (switching) return
        io.execute {
            val s = read()
            main.post { if (!switching) show(s) }
        }
    }

    override fun onClick() {
        val now = last ?: return
        if (switching) return
        switching = true
        show(now)
        io.execute {
            val result = runCatching { RootShell.shizukaJson("qlea", "transport", if (now.le) "a2dp" else "le", now.address) }
            // The earbuds disconnect and come back on the other transport: wait for that (about 15 s at most).
            var s = read()
            if (result.isSuccess) {
                for (i in 0 until 30) {
                    if (s?.le == !now.le) break
                    Thread.sleep(500)
                    s = read()
                }
            }
            main.post {
                switching = false
                result.exceptionOrNull()?.let {
                    val why = FeatureLabels.humanize(this, it.message ?: it.toString())
                    Toast.makeText(this, getString(R.string.request_failed, why), Toast.LENGTH_LONG).show()
                }
                show(s)
            }
        }
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun show(s: State?) {
        if (!switching) last = s
        val tile = qsTile ?: return
        tile.state = when {
            s == null -> Tile.STATE_UNAVAILABLE
            s.le -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.subtitle = when {
            switching -> getString(R.string.mode_switching)
            s == null -> getString(R.string.tile_no_device)
            else -> s.codec
        }
        tile.updateTile()
    }

    /** The connected earbuds and their codec, or null when none (or no root). */
    private fun read(): State? {
        val h = runCatching { RootShell.shizukaJson("status") }.getOrNull()?.optJSONObject("helper_status") ?: return null
        h.optJSONObject("device")?.let { d ->
            val codec = CodecLabels.name(this, d.optInt("codec_type"), d.optLong("codec_specific1"))
            val rate = d.optInt("sample_rate_hz").takeIf { it > 0 }?.let { " · ${CodecLabels.khz(it)} kHz" }.orEmpty()
            return State(d.optString("address"), le = false, codec = codec + rate)
        }
        val qlea = h.optJSONObject("qlea")
        val le = qlea?.optJSONObject("le_device") ?: return null
        val qleaOn = h.optJSONObject("features")?.optJSONObject("qlea").isOn()
        val priority = qlea.optString("priority")
        val linkRate = h.optJSONObject("link")?.takeIf { it.optBoolean("active") }
            ?.optJSONObject("qlea")?.optInt("sample_rate_hz")?.takeIf { it > 0 }
        val codec = when {
            !qleaOn -> "LC3"
            priority == "lc3_ll" -> "LC3 Low Latency"
            priority == "lc3" -> "LC3"
            else -> {
                val hz = linkRate ?: if (priority == "96k") 96000 else 48000
                "aptX Adaptive LE · ${CodecLabels.khz(hz)} kHz"
            }
        }
        return State(le.optString("address"), le = true, codec = codec)
    }

    private fun JSONObject?.isOn() = this != null && optString("phase") != "off" && !optBoolean("pending_apply")
}
