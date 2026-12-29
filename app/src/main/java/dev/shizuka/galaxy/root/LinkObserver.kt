// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.system.Os
import android.system.OsConstants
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
    private val daemonLock = Any()
    private val cleanupSpawnLock = Any()
    @Volatile private var process: Process? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var rssiThread: Thread? = null
    @Volatile private var daemonCleanupThread: Thread? = null
    @Volatile private var daemonCleanupPending = false
    @Volatile private var daemonCleanupNextAtMs = 0L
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

    /** Clear a transient dsplog failure, but keep a missing binary visible until it is installed. */
    private fun clearTransientError() {
        if (lastError != "${reader.path} is missing") lastError = null
    }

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
        // A stale dsplog failure (e.g. exit 70 while switching to LE Audio) must not
        // keep masking the link view after playback stops or QLEA/LC3 takes over.
        if (!streaming || !expectAptx) clearTransientError()
        val wantRssi = wanted && streaming && controllerRssi != null && deviceAddress != null
        if (wantDsplog && !running && now >= retryAt) start()
        if (wantRssi && rssiThread?.isAlive != true) startRssi()
        if (!wantRssi && rssiThread != null) stopRssi()
        if (!wanted) {
            if (running || rssiThread != null) stop()
            else clearTransientError()
        } else if (running && !expectAptx) {
            stopDsplog()
        } else if (running && !streaming) {
            if (pausedSinceMs == 0L) pausedSinceMs = now
            if (shouldStopDsplogForPause(streaming, pausedSinceMs, now)) stopDsplog()
        }
        if (
            daemonCleanupPending && !running && now >= daemonCleanupNextAtMs &&
            !shouldDeferDaemonRestart(streaming, StreamRestart.phoneState())
        ) {
            daemonCleanupNextAtMs = now + DAEMON_CHECK_RETRY_MS
            scheduleDaemonCleanup(settleMs = 0L)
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
        clearTransientError()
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
            runCatching { reader.close() }
        }
    }

    private fun run() {
        val started = System.currentTimeMillis()
        var proc: Process? = null
        var dsplogStarted = false
        try {
            if (thread === Thread.currentThread()) clearTransientError()
            if (!ensureWatched()) {
                if (thread === Thread.currentThread()) {
                    lastError = "audioadsprpcd is not watching $FARF_DIR"
                    log("link: audioadsprpcd is not watching $FARF_DIR")
                }
                retryAt = System.currentTimeMillis() + RETRY_MS
                return
            }
            if (thread !== Thread.currentThread()) return // stopped meanwhile
            val p = ProcessBuilder(reader.path, RUN_SECONDS.toString()).redirectErrorStream(false).start()
            dsplogStarted = true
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
                if (thread === Thread.currentThread()) lastError = null
            } else if (code != 143) {
                val detail = "dsplog exited with $code${if (err.isEmpty()) "" else ": $err"}"
                if (thread === Thread.currentThread()) lastError = detail
                log("link: $detail")
            }
            // A quick failure is retried later, a finished run right away.
            if (thread === Thread.currentThread() && code != 0 && System.currentTimeMillis() - started < 10_000) {
                retryAt = System.currentTimeMillis() + RETRY_MS
            }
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
                if (p.isAlive) {
                    Thread.interrupted()
                    p.destroy()
                    runCatching { p.waitFor(1500, TimeUnit.MILLISECONDS) }
                }
            }
            synchronized(procLock) {
                if (proc != null && process === proc) process = null
            }
            if (dsplogStarted) scheduleDaemonCleanup()
        }
    }

    /** Restarts audioadsprpcd (audio PD) if it does not watch the FARF directory. */
    private fun ensureWatched(): Boolean = synchronized(daemonLock) {
        val pid = Sys.servicePid(DAEMON) ?: findDaemonPid()
        if (pid == null) {
            log("link: audioadsprpcd process not found")
            return false
        }
        val inode = runCatching { Os.stat(FARF_DIR).st_ino }.getOrNull()
        if (inode == null) {
            log("link: cannot stat $FARF_DIR")
            return false
        }
        if (watches(pid, inode)) return true
        if (shouldDeferEnsureWatched(StreamRestart.phoneState())) {
            log("link: audioadsprpcd ($pid) does not watch $FARF_DIR; skipping restart during call")
            return false
        }
        log("link: audioadsprpcd ($pid) does not watch $FARF_DIR (started before /data); restarting it")
        val newPid = Sys.restartService(DAEMON, 10_000)
        daemonCleanupPending = false
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end && !watches(newPid, inode)) Thread.sleep(200)
        val ok = watches(newPid, inode)
        if (!ok) log("link: restarted audioadsprpcd ($newPid) still does not watch $FARF_DIR")
        return ok
    }

    /** Fallback for builds where init.svc_debug_pid.<service> is unavailable; matches dsplog.c. */
    private fun findDaemonPid(): Int? {
        var found: Int? = null
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid < 2) continue
            val raw = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: continue
            val args = raw.toString(Charsets.UTF_8).split('\u0000')
            // One UI 9 (Z Flip5) drops the trailing "adsp" argument.
            if (args.size >= 2 &&
                args[0] == "/vendor/bin/audioadsprpcd" && args[1] == "audiopd"
            ) {
                if (found != null) return null // ambiguous: let dsplog report it
                found = pid
            }
        }
        return found
    }

    private fun scheduleDaemonCleanup(settleMs: Long = SPIN_SETTLE_MS) {
        synchronized(cleanupSpawnLock) {
            if (daemonCleanupThread?.isAlive == true) return
            daemonCleanupThread = Thread({
                try {
                    recoverSpinningDaemon(settleMs)
                } finally {
                    synchronized(cleanupSpawnLock) {
                        if (daemonCleanupThread === Thread.currentThread()) daemonCleanupThread = null
                    }
                }
            }, "link-daemon-cleanup").apply {
                isDaemon = true
                start()
            }
        }
    }

    /**
     * Qualcomm's libadsprpc.so calls adspmsgd_stop_thread() before ADSPMSGD_DEINIT on
     * IN_DELETE of audioadsprpcd.farf. If playback has already stopped, file_watcher_thread
     * spins at 100% CPU indefinitely. Restart the daemon once dsplog has removed the file.
     */
    private fun recoverSpinningDaemon(settleMs: Long) {
        try {
            if (settleMs > 0L) Thread.sleep(settleMs)
            // Wait briefly if dsplog's watchdog child is still finishing unlink of the FARF file.
            val farf = File(FARF_FILE)
            var waits = 0
            while (farf.exists() && thread?.isAlive != true && waits < 5) {
                Thread.sleep(200L)
                waits++
            }
            synchronized(daemonLock) {
                if (thread?.isAlive == true || farf.exists()) return
                if (shouldDeferDaemonRestart(streaming, StreamRestart.phoneState())) {
                    daemonCleanupPending = true
                    daemonCleanupNextAtMs = System.currentTimeMillis() + DAEMON_CHECK_RETRY_MS
                    return
                }
                val pid = Sys.servicePid(DAEMON) ?: findDaemonPid()
                if (pid == null) {
                    daemonCleanupPending = false
                    return
                }
                if (!isDaemonSpinning(pid)) {
                    daemonCleanupPending = false
                    return
                }
                if (thread?.isAlive == true || farf.exists()) return
                if (shouldDeferDaemonRestart(streaming, StreamRestart.phoneState())) {
                    daemonCleanupPending = true
                    daemonCleanupNextAtMs = System.currentTimeMillis() + DAEMON_CHECK_RETRY_MS
                    val reason = if (streaming) "during playback" else "during call"
                    log("link: audioadsprpcd ($pid) is spinning after dsplog exit; deferring restart $reason")
                    return
                }
                log("link: audioadsprpcd ($pid) is spinning after dsplog exit (libadsprpc IN_DELETE bug); restarting it")
                val newPid = Sys.restartService(DAEMON, 10_000)
                daemonCleanupPending = false
                val inode = runCatching { Os.stat(FARF_DIR).st_ino }.getOrNull()
                if (inode != null) {
                    val end = System.currentTimeMillis() + 3000
                    while (System.currentTimeMillis() < end && !watches(newPid, inode)) Thread.sleep(200)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            log("link: audioadsprpcd spin recovery failed: ${t.message}")
        }
    }

    private fun readThreadStats(pid: Int): Map<Int, ThreadStat> {
        val tasks = File("/proc/$pid/task").listFiles() ?: return emptyMap()
        val out = HashMap<Int, ThreadStat>(tasks.size)
        for (dir in tasks) {
            val tid = dir.name.toIntOrNull() ?: continue
            val text = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
            parseThreadStat(text)?.let { out[tid] = it }
        }
        return out
    }

    private fun isDaemonSpinning(pid: Int): Boolean {
        val before = readThreadStats(pid)
        if (before.isEmpty()) return false
        Thread.sleep(SPIN_SAMPLE_MS)
        val after = readThreadStats(pid)
        val clkTck = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).takeIf { it > 0L } ?: 100L
        return hasSpinningThread(before, after, SPIN_SAMPLE_MS, clkTck)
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
        internal const val SPIN_SETTLE_MS = 1_000L
        internal const val SPIN_SAMPLE_MS = 500L
        internal const val SPIN_THRESHOLD_PERCENT = 60L
        private const val DAEMON_CHECK_RETRY_MS = 10_000L
        private const val FARF_DIR = "/data/vendor/audio_dsp"
        private const val FARF_FILE = "$FARF_DIR/audioadsprpcd.farf"
        private const val DAEMON = "vendor.audioadsprpcd_audiopd"
        private const val LINGER_MS = 12_000L
        private const val RETRY_MS = 30_000L
        private const val RSSI_FAST_MS = 100L
        private const val RSSI_SLOW_MS = 1_000L
        private const val RUN_SECONDS = 600

        internal data class ThreadStat(val state: Char, val utime: Long)

        internal fun parseThreadStat(statText: String): ThreadStat? {
            val end = statText.lastIndexOf(") ")
            if (end < 0) return null
            val fields = statText.substring(end + 2).trim().split(' ')
            if (fields.size <= 12) return null
            val state = fields[0].firstOrNull() ?: return null
            val utime = fields[11].toLongOrNull() ?: return null
            val stime = fields[12].toLongOrNull() ?: 0L
            return ThreadStat(state, utime + stime)
        }

        internal fun hasRunningThread(stats: Map<Int, ThreadStat>): Boolean =
            stats.values.any { it.state == 'R' }

        internal fun hasSpinningThread(
            before: Map<Int, ThreadStat>,
            after: Map<Int, ThreadStat>,
            sampleMs: Long,
            clkTck: Long,
            thresholdPercent: Long = SPIN_THRESHOLD_PERCENT,
        ): Boolean {
            if (sampleMs <= 0L || clkTck <= 0L || thresholdPercent <= 0L) return false
            val limit = sampleMs * clkTck * thresholdPercent
            for ((tid, prev) in before) {
                val next = after[tid] ?: continue
                val delta = next.utime - prev.utime
                if (delta > 0L && delta * 1000L * 100L >= limit) return true
            }
            return false
        }

        internal fun shouldStopDsplogForPause(
            streaming: Boolean,
            pausedSinceMs: Long,
            nowMs: Long,
            graceMs: Long = PAUSE_GRACE_MS,
        ): Boolean = !streaming && pausedSinceMs > 0L && nowMs - pausedSinceMs >= graceMs

        internal fun shouldDeferDaemonRestart(streaming: Boolean, phoneState: Int): Boolean =
            streaming || phoneState != 0

        /**
         * ensureWatched() runs on the dsplog start path (which only executes while streaming == true),
         * so it must not defer on streaming or devices whose audioadsprpcd boots before /data (e.g. Fold8)
         * can never establish the FARF directory watch.
         */
        internal fun shouldDeferEnsureWatched(phoneState: Int): Boolean = phoneState != 0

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
