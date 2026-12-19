// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.system.Os
import dev.shizuka.galaxy.core.LinkStats
import dev.shizuka.galaxy.core.Paths
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Runs native/dsplog while the app shows the link (design #20: details only
 * while the app is open) and keeps [LinkStats] from its lines.
 *
 * The app asks for it by touching [REQUEST] (`shizuka status --observe`); the
 * reader stops [LINGER_MS] after the last request.
 *
 * audioadsprpcd only notices the FARF file if it watches /data/vendor/audio_dsp.
 * It starts before /data is mounted, so at boot it does not: restart it once
 * (seen not to disturb playback or the audio HAL on SM-S931Z).
 */
class LinkObserver(
    moduleDir: File,
    private val log: (String) -> Unit,
    private val controllerRssi: ControllerRssi? = null,
) {
    private val reader = File(moduleDir, "native/dsplog")
    private val stats = LinkStats()
    private val lock = Any()
    private val procLock = Any()
    @Volatile private var process: Process? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var rssiThread: Thread? = null
    @Volatile private var deviceAddress: String? = null
    @Volatile private var backgroundWanted = false
    @Volatile private var streaming = false
    @Volatile private var pausedSinceMs = 0L
    @Volatile private var appObservingCached = false
    @Volatile var lastError: String? = null
        private set
    @Volatile private var retryAt = 0L
    private var lastLoggedMode: String? = null
    private var lastLoggedModeAtMs = 0L

    /** Whether the app recently requested live 10 Hz link observation (refreshed on [tick]). */
    fun isAppObserving(): Boolean = appObservingCached

    /** Whether Bluetooth audio is currently streaming. */
    fun isStreaming(): Boolean = streaming

    private fun checkAppObserving(now: Long): Boolean =
        now - REQUEST.lastModified() < LINGER_MS

    /** Whether either the app or the playback status notification wants link observation. */
    fun isObserving(now: Long = System.currentTimeMillis()): Boolean =
        appObservingCached || backgroundWanted

    /** Keeps dsplog and controller RSSI running (at 1 Hz RSSI) while status notification is active. */
    fun setBackgroundWanted(wanted: Boolean) { backgroundWanted = wanted }

    /**
     * Whether Bluetooth audio is playing. audioadsprpcd only allocates the log ring
     * dsplog reads while audio runs on the DSP, so idle starts would fail every time
     * (exit 70). A new stream retries at once, whatever failed before it.
     */
    fun setStreaming(now: Boolean) {
        if (now) {
            if (!streaming) retryAt = 0L
            pausedSinceMs = 0L
        } else if (streaming) {
            pausedSinceMs = System.currentTimeMillis()
        }
        streaming = now
    }

    /** Call from the helper's tick (main looper) to start/stop background readers. */
    fun tick(expectAptx: Boolean = true) {
        val now = System.currentTimeMillis()
        appObservingCached = checkAppObserving(now)
        val wanted = appObservingCached || backgroundWanted
        val running = thread?.isAlive == true
        val wantDsplog = wanted && expectAptx && streaming
        val wantRssi = wanted && streaming && controllerRssi != null && deviceAddress != null
        if (wantDsplog && !running && now >= retryAt) start()
        if (wantRssi && rssiThread?.isAlive != true) startRssi()
        if (!wantRssi && rssiThread != null) stopRssi()
        if (!wanted) {
            if (running || rssiThread != null) stop()
        } else if (running && !expectAptx) {
            stopDsplog()
        } else if (running && !streaming) {
            if (pausedSinceMs == 0L) pausedSinceMs = now
            if (shouldStopDsplogForPause(streaming, pausedSinceMs, now)) stopDsplog()
        }
    }

    /** Appends one history sample at the caller's fixed-rate cadence (app open only). */
    fun sampleOnce() {
        if (!isAppObserving()) return
        synchronized(lock) { stats.sample(monotonicS()) }
    }

    /** Whether the quality lock has cut the encoder's feedback link (its RSSI is then the hook's). */
    fun setFeedbackCut(cut: Boolean) = synchronized(lock) { stats.feedbackCut = cut }

    /** Active A2DP device address for controller RSSI reads, or null when disconnected. */
    fun setDeviceAddress(address: String?) { deviceAddress = address }

    /** The link for status.json, or null when not observing. */
    fun statusJson(): JSONObject? {
        if (thread?.isAlive != true && rssiThread?.isAlive != true) return null
        return synchronized(lock) { stats.toJson(monotonicS()) }
    }

    /** Latest fresh controller RSSI (usable for non-aptX codecs during playback). */
    fun controllerRssiDbm(): Int? = synchronized(lock) { stats.latestControllerRssi(monotonicS()) }

    /** Latest fresh bilateral QLEA health snapshot (for bad-CIS-anchor detection), or null. */
    fun qleaHealthSnapshot(): dev.shizuka.galaxy.core.QleaHealthSnapshot? {
        if (thread?.isAlive != true) return null
        return synchronized(lock) { stats.qlea.healthSnapshot(monotonicS()) }
    }

    /** Clears QLEA per-ear sliding rate windows when the helper explicitly reopens the LE stream. */
    fun notifyQleaStreamRestart() {
        synchronized(lock) { stats.qlea.onStreamRestart() }
    }

    private fun start() {
        if (!reader.isFile) {
            retryAt = Long.MAX_VALUE
            lastError = "${reader.path} is missing"
            log("link: ${reader.path} is missing")
            return
        }
        thread = Thread({ run() }, "link-observer").apply { isDaemon = true; start() }
    }

    private fun startRssi() {
        val reader = controllerRssi ?: return
        rssiThread = Thread({ runRssi(reader) }, "link-rssi").apply { isDaemon = true; start() }
    }

    private fun stopRssi() {
        val rt = rssiThread
        rssiThread = null
        rt?.interrupt()
    }

    private fun stopDsplog() {
        val t = thread
        thread = null
        t?.interrupt()
        val p = synchronized(procLock) {
            val cur = process
            process = null
            cur
        }
        if (p != null) {
            Thread({
                runCatching {
                    p.destroy()
                    if (!p.waitFor(500, TimeUnit.MILLISECONDS)) {
                        p.destroyForcibly()
                        p.waitFor(100, TimeUnit.MILLISECONDS)
                    }
                }
            }, "link-dsplog-reap").apply { isDaemon = true; start() }
        }
        synchronized(lock) {
            lastLoggedMode = null
            lastLoggedModeAtMs = 0L
        }
    }

    fun stop() {
        stopDsplog()
        stopRssi()
        synchronized(lock) {
            stats.clearHistory()
        }
    }

    private fun runRssi(reader: ControllerRssi) {
        try {
            while (rssiThread === Thread.currentThread()) {
                val addr = deviceAddress
                if (addr != null) {
                    val rssi = runCatching { reader.read(addr) }.getOrNull()
                    if (rssi != null) synchronized(lock) { stats.feedControllerRssi(monotonicS(), rssi) }
                }
                val pollMs = if (isAppObserving()) RSSI_FAST_MS else RSSI_SLOW_MS
                try {
                    Thread.sleep(pollMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } finally {
            if (rssiThread === Thread.currentThread()) runCatching { reader.close() }
        }
    }

    private fun run() {
        val started = System.currentTimeMillis()
        var proc: Process? = null
        try {
            if (!ensureWatched()) {
                retryAt = System.currentTimeMillis() + RETRY_MS
                return
            }
            if (thread !== Thread.currentThread()) return // stopped meanwhile
            val p = ProcessBuilder(reader.path, RUN_SECONDS.toString()).redirectErrorStream(false).start()
            val keep = synchronized(procLock) {
                if (thread !== Thread.currentThread()) {
                    false
                } else {
                    process = p
                    true
                }
            }
            if (!keep) {
                runCatching { p.outputStream.close() }
                runCatching { p.inputStream.close() }
                runCatching { p.errorStream.close() }
                p.destroy()
                return
            }
            proc = p
            p.outputStream.close()
            val errBuf = StringBuffer()
            val errDrainer = Thread({
                runCatching {
                    p.errorStream.bufferedReader().use { r ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val n = r.read(chunk)
                            if (n < 0) break
                            if (errBuf.length < 4096) errBuf.append(chunk, 0, minOf(n, 4096 - errBuf.length))
                        }
                    }
                }
            }, "link-stderr").apply { isDaemon = true; start() }
            p.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (thread !== Thread.currentThread()) { p.destroy(); break }
                    if (lastError != null) lastError = null
                    val logLine = synchronized(lock) {
                        stats.feed(line)
                        val transition = modeTag()
                        val nowMs = System.currentTimeMillis()
                        if (shouldLogModeTransition(transition, lastLoggedMode, nowMs, lastLoggedModeAtMs)) {
                            lastLoggedMode = transition
                            lastLoggedModeAtMs = nowMs
                            transition
                        } else {
                            null
                        }
                    }
                    if (logLine != null) log("link: $logLine")
                }
            }
            val code = p.waitFor()
            runCatching { errDrainer.join(500) }
            val err = errBuf.toString().trim()
            if (code == 0) {
                lastError = null
            } else if (code != 143) {
                val detail = "dsplog exited with $code${if (err.isEmpty()) "" else ": $err"}"
                if (thread === Thread.currentThread()) lastError = detail
                log("link: $detail")
            }
            // A quick failure is retried later, a finished run right away.
            if (code != 0 && System.currentTimeMillis() - started < 10_000) retryAt = System.currentTimeMillis() + RETRY_MS
        } catch (t: Throwable) {
            if (thread === Thread.currentThread()) {
                val detail = "observer failed: ${t.message}"
                lastError = detail
                log("link: $detail")
                retryAt = System.currentTimeMillis() + RETRY_MS
            }
        } finally {
            proc?.let { p ->
                runCatching { p.outputStream.close() }
                runCatching { p.inputStream.close() }
                runCatching { p.errorStream.close() }
                if (p.isAlive) p.destroy()
            }
            synchronized(procLock) {
                if (proc != null && process === proc) process = null
            }
        }
    }

    /** Restarts audioadsprpcd (audio PD) if it does not watch the FARF directory. */
    private fun ensureWatched(): Boolean {
        val pid = Sys.servicePid(DAEMON) ?: return true
        val inode = runCatching { Os.stat(FARF_DIR).st_ino }.getOrNull() ?: return true
        if (watches(pid, inode)) return true
        if (StreamRestart.phoneState() != 0) {
            log("link: audioadsprpcd ($pid) does not watch $FARF_DIR; skipping restart during call")
            return false
        }
        log("link: audioadsprpcd ($pid) does not watch $FARF_DIR (started before /data); restarting it")
        val newPid = Sys.restartService(DAEMON, 10_000)
        val end = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < end && !watches(newPid, inode)) Thread.sleep(200)
        return true
    }

    private fun watches(pid: Int, inode: Long): Boolean {
        val hex = "ino:" + java.lang.Long.toHexString(inode) + " "
        val fds = File("/proc/$pid/fdinfo").listFiles() ?: return false
        return fds.any { f -> runCatching { f.readText() }.getOrNull()?.lineSequence()?.any { it.startsWith("inotify wd:") && hex in it } == true }
    }

    private fun monotonicS() = System.nanoTime() / 1e9

    /** Concise mode label for transition logging ("Lossless" vs "Lossy"). Caller holds [lock]. */
    private fun modeTag(): String? {
        val now = monotonicS()
        if (stats.qlea.active(now)) {
            return formatQleaModeTag(stats.qlea.state, stats.qlea.qhsLevel, stats.qlea.lossless)
        }
        if (!stats.a2dpLevelFresh(now)) return null
        val ll = stats.lossless ?: return null
        val lv = stats.level ?: return null
        return "a2dp level $lv -> ${if (ll) "Lossless" else "Lossy"}"
    }

    companion object {
        val REQUEST = File(Paths.STATE_DIR, "observe")
        const val SAMPLE_MS = 100L
        internal const val PAUSE_GRACE_MS = 5_000L
        internal const val MODE_LOG_MIN_INTERVAL_MS = 1_000L
        private const val FARF_DIR = "/data/vendor/audio_dsp"
        private const val DAEMON = "vendor.audioadsprpcd_audiopd"
        private const val LINGER_MS = 12_000L
        private const val RETRY_MS = 30_000L
        private const val RSSI_FAST_MS = 100L
        private const val RSSI_SLOW_MS = 1_000L
        private const val RUN_SECONDS = 600

        internal fun shouldStopDsplogForPause(
            streaming: Boolean,
            pausedSinceMs: Long,
            nowMs: Long,
            graceMs: Long = PAUSE_GRACE_MS,
        ): Boolean = !streaming && pausedSinceMs > 0L && nowMs - pausedSinceMs >= graceMs

        internal fun formatQleaModeTag(state: String?, qhsLevel: Int?, lossless: Boolean?): String? {
            val st = state ?: return null
            val ll = lossless ?: return null
            val qhs = qhsLevel?.let { " qhs=$it" } ?: ""
            return "qlea $st$qhs -> ${if (ll) "Lossless" else "Lossy"}"
        }

        internal fun shouldLogModeTransition(
            transition: String?,
            lastLoggedMode: String?,
            nowMs: Long,
            lastLoggedAtMs: Long,
            minIntervalMs: Long = MODE_LOG_MIN_INTERVAL_MS,
        ): Boolean = transition != null && transition != lastLoggedMode &&
            (lastLoggedAtMs == 0L || nowMs - lastLoggedAtMs >= minIntervalMs)
    }
}
