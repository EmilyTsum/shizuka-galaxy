// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.system.Os
import dev.shizuka.galaxy.core.LinkStats
import dev.shizuka.galaxy.core.Paths
import java.io.File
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
    @Volatile private var process: Process? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var rssiThread: Thread? = null
    @Volatile private var deviceAddress: String? = null
    @Volatile private var backgroundWanted = false
    private var retryAt = 0L

    /** Whether the app recently requested live 10 Hz link observation. */
    fun isAppObserving(now: Long = System.currentTimeMillis()): Boolean =
        now - REQUEST.lastModified() < LINGER_MS

    /** Whether either the app or the playback status notification wants link observation. */
    fun isObserving(now: Long = System.currentTimeMillis()): Boolean =
        isAppObserving(now) || backgroundWanted

    /** Keeps dsplog and controller RSSI running (at 1 Hz RSSI) while status notification is active. */
    fun setBackgroundWanted(wanted: Boolean) { backgroundWanted = wanted }

    /** Call from the helper's tick (main looper) to start/stop background readers. */
    fun tick() {
        val now = System.currentTimeMillis()
        val wanted = isObserving(now)
        val running = thread?.isAlive == true
        if (wanted && !running && now >= retryAt) start()
        if (wanted && controllerRssi != null && rssiThread?.isAlive != true) startRssi()
        if (!wanted && (running || rssiThread != null)) stop()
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

    private fun start() {
        if (!reader.isFile) { retryAt = Long.MAX_VALUE; log("link: ${reader.path} is missing"); return }
        thread = Thread({ run() }, "link-observer").apply { isDaemon = true; start() }
    }

    private fun startRssi() {
        val reader = controllerRssi ?: return
        rssiThread = Thread({ runRssi(reader) }, "link-rssi").apply { isDaemon = true; start() }
    }

    private fun stop() {
        process?.destroy()
        thread = null
        val rt = rssiThread
        rssiThread = null
        rt?.interrupt()
        synchronized(lock) { stats.clearHistory() }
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
        try {
            ensureWatched()
            if (thread !== Thread.currentThread()) return // stopped meanwhile
            val p = ProcessBuilder(reader.path, RUN_SECONDS.toString()).redirectErrorStream(false).start()
            process = p
            p.outputStream.close()
            p.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (thread !== Thread.currentThread()) { p.destroy(); break }
                    synchronized(lock) { stats.feed(line) }
                }
            }
            val code = p.waitFor()
            val err = p.errorStream.bufferedReader().readText().trim()
            if (code != 0 && code != 143) log("link: dsplog exited with $code${if (err.isEmpty()) "" else ": $err"}")
            // A quick failure is retried later, a finished run right away.
            if (code != 0 && System.currentTimeMillis() - started < 10_000) retryAt = System.currentTimeMillis() + RETRY_MS
        } catch (t: Throwable) {
            log("link: observer failed: ${t.message}")
            retryAt = System.currentTimeMillis() + RETRY_MS
        } finally {
            process = null
        }
    }

    /** Restarts audioadsprpcd (audio PD) if it does not watch the FARF directory. */
    private fun ensureWatched() {
        val pid = Sys.servicePid(DAEMON) ?: return
        val inode = runCatching { Os.stat(FARF_DIR).st_ino }.getOrNull() ?: return
        if (watches(pid, inode)) return
        log("link: audioadsprpcd ($pid) does not watch $FARF_DIR (started before /data); restarting it")
        val newPid = Sys.restartService(DAEMON, 10_000)
        val end = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < end && !watches(newPid, inode)) Thread.sleep(200)
    }

    private fun watches(pid: Int, inode: Long): Boolean {
        val hex = "ino:" + java.lang.Long.toHexString(inode) + " "
        val fds = File("/proc/$pid/fdinfo").listFiles() ?: return false
        return fds.any { f -> runCatching { f.readText() }.getOrNull()?.lineSequence()?.any { it.startsWith("inotify wd:") && hex in it } == true }
    }

    private fun monotonicS() = System.nanoTime() / 1e9

    companion object {
        val REQUEST = File(Paths.STATE_DIR, "observe")
        const val SAMPLE_MS = 100L
        private const val FARF_DIR = "/data/vendor/audio_dsp"
        private const val DAEMON = "vendor.audioadsprpcd_audiopd"
        private const val LINGER_MS = 12_000L
        private const val RETRY_MS = 30_000L
        private const val RSSI_FAST_MS = 100L
        private const val RSSI_SLOW_MS = 1_000L
        private const val RUN_SECONDS = 600
    }
}
