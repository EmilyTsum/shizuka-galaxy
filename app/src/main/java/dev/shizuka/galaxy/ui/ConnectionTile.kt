// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import dev.shizuka.galaxy.R
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.json.JSONObject

/**
 * Quick settings tile (design #4): LE Audio on or off for the connected Dual Mode
 * earbuds, that is aptX Adaptive LE over LE Audio, or aptX Adaptive / Lossless over
 * A2DP. The subtitle says what the earbuds use now. Reads and switches through
 * [ShizukaClient] and [Now], sharing parsing and formatting with the app.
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
    @Volatile private var listening = false
    @Volatile private var watchProcess: Process? = null
    @Volatile private var activeTask: Future<*>? = null
    private var switching = false
    private var clickGen = 0L

    override fun onStartListening() {
        listening = true
        if (switching) return
        activeTask?.cancel(true)
        activeTask = io.submit {
            val s = read()
            main.post { if (!switching && !destroyed) show(s) }
        }
    }

    override fun onStopListening() {
        listening = false
        if (switching) {
            // Keep an in-flight switchTransport() RPC running when the QS shade closes;
            // only stop the status --watch stream so we do not hold a background process.
            stopWatchProcessAsync(watchProcess)
            watchProcess = null
        } else {
            cancelPending()
        }
        super.onStopListening()
    }

    override fun onClick() {
        val now = last ?: return
        if (switching || now.pending) return
        switching = true
        val target = if (now.le) "a2dp" else "le"
        val myGen = ++clickGen
        show(State(now.address, now.le, now.codec, pending = true, target = target))
        activeTask = io.submit {
            var result: Result<JSONObject>? = null
            var s: State? = null
            try {
                result = runCatching { ShizukaClient.switchTransport(target, now.address) }
                // The earbuds disconnect and come back on the other transport:
                // stream a single bounded `status --watch` process instead of
                // polling with repeated root JVM forks (about 15 s at most).
                s = if (result.isSuccess) {
                    waitForSwitch(expectedLe = !now.le, timeoutMs = SWITCH_TIMEOUT_MS)
                } else {
                    read()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                val finalResult = result
                val finalState = s
                main.post {
                    if (myGen != clickGen) return@post
                    switching = false
                    if (destroyed || !listening) return@post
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
        listening = false
        cancelPending()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun cancelPending() {
        clickGen++
        switching = false
        stopWatchProcessAsync(watchProcess)
        watchProcess = null
        activeTask?.cancel(true)
        activeTask = null
        main.removeCallbacksAndMessages(null)
    }

    private fun waitForSwitch(expectedLe: Boolean, timeoutMs: Long): State? {
        if (destroyed || !listening) return null
        val p = runCatching { RootShell.start("--json", "status", "--watch") }.getOrNull()
            ?: return read()
        watchProcess = p
        val timeout = Runnable { stopWatchProcessAsync(p) }
        main.postDelayed(timeout, timeoutMs)
        var latest: State? = null
        val errDrainer = Thread({ runCatching { p.errorStream.use { it.copyTo(java.io.OutputStream.nullOutputStream()) } } }, "tile-watch-err")
            .apply { isDaemon = true; start() }
        try {
            BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { reader ->
                while (!destroyed && listening && !Thread.currentThread().isInterrupted) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("{")) continue
                    val frame = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
                    val st = stateFrom(Now(frame))
                    latest = st
                    if (st != null && !st.pending && !st.failed && st.le == expectedLe) break
                    if (st?.failed == true) break
                }
            }
        } catch (_: Exception) {
            // Stream closed by timeout, onStopListening, or process exit.
        } finally {
            main.removeCallbacks(timeout)
            stopWatchProcess(p)
            if (watchProcess === p) watchProcess = null
        }
        return latest ?: if (!destroyed && listening) read() else null
    }

    private fun stopWatchProcessAsync(p: Process?) {
        if (p == null) return
        Thread({ stopWatchProcess(p) }, "tile-watch-stop").apply { isDaemon = true }.start()
    }

    private fun stopWatchProcess(p: Process?) {
        if (p == null) return
        runCatching { p.outputStream.close() }
        runCatching { p.inputStream.close() }
        runCatching { p.errorStream.close() }
        runCatching { p.destroyForcibly() }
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
        val n = runCatching { ShizukaClient.readStatusNow(observe = false) }.getOrNull() ?: return null
        return stateFrom(n)
    }

    private fun stateFrom(n: Now): State? {
        if (!n.running || !n.qleaOn) return null

        val ts = n.transportSwitchState
        val tsPending = ts?.isPending == true
        val tsFailed = ts?.isFailed == true
        val tsTarget = ts?.target
        val text = StatusText(this)

        n.dev?.let { d ->
            val addr = n.address ?: return@let
            val codec = CodecLabels.name(this, d.optInt("codec_type", -1), d.optLong("codec_specific1"))
            val rate = d.optInt("sample_rate_hz").takeIf { it > 0 }?.let { " · ${CodecLabels.khz(it)} kHz" }.orEmpty()
            return State(addr, le = false, codec = codec + rate, pending = tsPending, target = tsTarget.takeIf { tsPending })
        }
        if (n.leDev != null) {
            val addr = n.address ?: return null
            return State(addr, le = true, codec = text.playing(n), pending = tsPending, target = tsTarget.takeIf { tsPending })
        }
        if (tsPending || tsFailed) {
            val prev = last
            val addr = ts?.address ?: prev?.address ?: return null
            val targetLe = tsTarget == "le"
            val leNow = prev?.le ?: !targetLe
            if (tsPending) {
                return State(addr, le = leNow, codec = getString(R.string.mode_switching), pending = true, target = tsTarget)
            }
            val err = ts?.error?.let { FeatureLabels.humanize(this, it) }
            val subtitle = err ?: getString(R.string.transport_switch_failed_short)
            return State(addr, le = leNow, codec = subtitle, failed = true)
        }
        return null
    }

    private companion object {
        const val SWITCH_TIMEOUT_MS = 15_000L
    }
}
