// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.stringOrNull
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Quick settings tile (design #4): LE Audio on or off for the connected Dual Mode
 * earbuds, that is aptX Adaptive LE over LE Audio, or aptX Adaptive / Lossless over
 * A2DP. The subtitle says what the earbuds use now. Reads and switches through the
 * CLI as root, like the app.
 */
class ConnectionTile : TileService() {
    private class State(
        val address: String,
        val le: Boolean,
        val codec: String,
        val pending: Boolean = false,
        val failed: Boolean = false,
        val target: String? = null,
    )

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var last: State? = null
    @Volatile private var destroyed = false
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
        if (switching || now.pending) return
        switching = true
        val target = if (now.le) "a2dp" else "le"
        show(State(now.address, now.le, now.codec, pending = true, target = target))
        io.execute {
            var result: Result<JSONObject>? = null
            var s: State? = null
            try {
                result = runCatching { RootShell.shizukaJson("qlea", "transport", target, now.address) }
                // The earbuds disconnect and come back on the other transport: wait for that (about 15 s at most).
                s = read()
                if (result.isSuccess) {
                    for (i in 0 until 30) {
                        if (s != null && !s.pending && !s.failed && s.le == !now.le) break
                        if (s?.failed == true) break
                        Thread.sleep(500)
                        s = read()
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                val finalResult = result
                val finalState = s
                main.post {
                    switching = false
                    if (destroyed) return@post
                    finalResult?.exceptionOrNull()?.let { err ->
                        if (err !is InterruptedException && err.cause !is InterruptedException) {
                            val why = FeatureLabels.humanize(this, err.message ?: err.toString())
                            Toast.makeText(this, getString(R.string.request_failed, why), Toast.LENGTH_LONG).show()
                        }
                    }
                    show(finalState)
                }
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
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
            switching || s?.pending == true -> when (s?.target) {
                "le" -> getString(R.string.mode_switching_to, getString(R.string.connection_le))
                "a2dp" -> getString(R.string.mode_switching_to, getString(R.string.connection_a2dp))
                else -> getString(R.string.mode_switching)
            }
            s == null -> getString(R.string.tile_no_device)
            else -> s.codec
        }
        tile.updateTile()
    }

    /** The connected earbuds and their codec, or null when none (or no root / QLEA off). */
    private fun read(): State? {
        val root = runCatching { RootShell.shizukaJson("status") }.getOrNull() ?: return null
        if (!root.optBoolean("helper_running")) return null
        val h = root.optJSONObject("helper_status") ?: return null
        val qleaOn = h.optJSONObject("features")?.optJSONObject("qlea").isOn()
        if (!qleaOn) return null

        val ts = h.optJSONObject("transport_switch")
        val tsState = ts?.stringOrNull("state")
        val tsPending = tsState == "pending"
        val tsFailed = tsState == "failed"
        val tsTarget = ts?.stringOrNull("target")

        h.optJSONObject("device")?.let { d ->
            val addr = d.stringOrNull("address") ?: return@let
            val codec = CodecLabels.name(this, d.optInt("codec_type", -1), d.optLong("codec_specific1"))
            val rate = d.optInt("sample_rate_hz").takeIf { it > 0 }?.let { " · ${CodecLabels.khz(it)} kHz" }.orEmpty()
            return State(addr, le = false, codec = codec + rate, pending = tsPending, target = tsTarget.takeIf { tsPending })
        }
        val qlea = h.optJSONObject("qlea")
        qlea?.optJSONObject("le_device")?.let { le ->
            val addr = le.stringOrNull("address") ?: return@let
            val priority = qlea.stringOrNull("priority") ?: "48k"
            val activeLink = h.optJSONObject("link")?.takeIf { it.optBoolean("active") }
            val linkRate = activeLink?.optJSONObject("qlea")?.optInt("sample_rate_hz")?.takeIf { it > 0 }
            val codec = when {
                activeLink != null && linkRate != null -> getString(
                    if (activeLink.optBoolean("lossless")) R.string.now_qlea_lossless else R.string.now_qlea,
                    CodecLabels.khz(linkRate),
                )
                priority == "lc3_ll" -> getString(R.string.now_le_lc3_ll)
                priority == "lc3" -> getString(R.string.now_le_lc3)
                activeLink != null -> getString(R.string.now_le_audio)
                priority == "96k" -> getString(R.string.now_qlea, CodecLabels.khz(96000))
                else -> getString(R.string.now_qlea_lossless, CodecLabels.khz(48000))
            }
            return State(addr, le = true, codec = codec, pending = tsPending, target = tsTarget.takeIf { tsPending })
        }
        if (tsPending || tsFailed) {
            val prev = last
            val addr = ts?.stringOrNull("address") ?: prev?.address ?: return null
            val targetLe = tsTarget == "le"
            val leNow = prev?.le ?: !targetLe
            if (tsPending) {
                return State(addr, le = leNow, codec = getString(R.string.mode_switching), pending = true, target = tsTarget)
            }
            val err = ts?.stringOrNull("error")?.let { FeatureLabels.humanize(this, it) }
            val subtitle = err ?: getString(R.string.transport_switch_failed_short)
            return State(addr, le = leNow, codec = subtitle, failed = true)
        }
        return null
    }

    private fun JSONObject?.isOn() = this != null && stringOrNull("phase") != "off" && !optBoolean("pending_apply")
}
