// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.stringOrNull
import java.util.concurrent.Executors
import org.json.JSONObject

/** One status frame from the CLI, read once. */
internal class Now(s: JSONObject) {
    val running = s.optBoolean("helper_running")
    val moduleVersion: String? = s.stringOrNull("module_version")
    /** The commit and time the module ZIP was built from. */
    val moduleBuild: String? = s.stringOrNull("module_build")
    val oldModule = s.optBoolean("old_module_present")
    val h: JSONObject? = s.optJSONObject("helper_status")
    /** The active A2DP device; when there is one, it is what plays. */
    val dev: JSONObject? = h?.optJSONObject("device")
    val qlea: JSONObject? = h?.optJSONObject("qlea")
    /** The active LE Audio device, when no A2DP device is active. */
    val leDev: JSONObject? = qlea?.optJSONObject("le_device")?.takeIf { dev == null }
    val link: JSONObject? = h?.optJSONObject("link")
    val linkError: String? = h?.stringOrNull("link_error")
    val transportSwitch: JSONObject? = h?.optJSONObject("transport_switch")
    val codecSwitch: JSONObject? = h?.optJSONObject("codec_switch")
    val codecSettling: Boolean = codecSwitch?.optBoolean("settling") == true
    val recovering: Boolean = h?.optBoolean("recovering") == true
    val aptxLlSupported: Boolean = h?.optBoolean("aptx_ll_supported", true) != false
    val aptxLlMaxRateHz: Int? = h?.optInt("aptx_ll_max_rate_hz", 0)?.takeIf { it > 0 }

    /** Typed views parsed once per frame for UI screens and tiles. */
    val qleaState: QleaState = QleaState.parse(qlea, a2dpActive = dev != null)
    val linkState: LinkState? = LinkState.parse(link)
    val transportSwitchState: TransportSwitchState? = TransportSwitchState.parse(transportSwitch)

    fun feature(key: String): JSONObject? = h?.optJSONObject("features")?.optJSONObject(key)
    fun phase(key: String): String = feature(key)?.stringOrNull("phase") ?: "off"
    /** aptX Adaptive LE is on and applied, so its LE settings matter. */
    val qleaOn = feature("qlea")?.let { it.stringOrNull("phase") != "off" && !it.optBoolean("pending_apply") } == true
    val lePriorityEnum: QleaPriority = qleaState.priority
    val lePriority: String = lePriorityEnum.key
    val leQuality: QleaQuality = qleaState.quality
    val leLatency: dev.shizuka.galaxy.core.QleaLatency = qleaState.latency
    val leGameMode: Boolean = qleaOn && lePriorityEnum == QleaPriority.LC3_LL
    val leUsesAptx: Boolean = qleaOn && lePriorityEnum.isAptx
    val connected = dev != null || leDev != null
    val streaming = linkState?.active == true
    val name: String? = (dev ?: leDev)?.let { it.stringOrNull("name") ?: it.stringOrNull("address") }
    val address: String? = (dev ?: leDev)?.stringOrNull("address")
    /** The Classic lock level the open graph holds, or 0 when none holds. */
    val lockHeld: Int = h?.optJSONObject("quality_lock")?.takeIf { it.stringOrNull("graph") == "ok" }?.optInt("level") ?: 0
}

/**
 * The status stream and the requests, shared by every screen.
 *
 * While any screen is visible one `shizuka --json status --observe --watch`
 * process streams frames to it; moving between screens keeps the process
 * (it stops a moment after the last screen goes), and a new screen draws the
 * last frame at once. Requests mark a [busy] key so every screen disables
 * what is in flight, and all screens redraw when one ends.
 */
internal object StatusHub {
    /** [now] is null when the module cannot be reached (no root, not installed). */
    fun interface Listener { fun onStatus(now: Now?) }

    object Busy {
        const val APPLY = "apply"
        const val NOTIFY = "notify"
        const val CODEC = "codec"
        const val CODEC_AUTO = "codec-auto"
        const val LE_PRIORITY = "le-priority"
        const val LE_QUALITY = "le-quality"
        const val LE_LATENCY = "le-latency"
        const val LE_RESTART = "le-restart"
        const val LE_CONNECTION = "le-connection"
        fun feature(key: String) = "feature-$key"
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val io = Executors.newSingleThreadExecutor { Thread(it, "shizuka-requests").apply { isDaemon = true } }
    private val listeners = LinkedHashSet<Listener>()
    private lateinit var app: Context

    private val busyCounts = mutableMapOf<String, Int>()
    /** Requests in flight (see [Busy]), refcounted so overlapping requests never clear early. */
    val busy: Set<String> get() = busyCounts.keys
    val leBusy get() = busy.any { it.startsWith("le-") }
    /** Last non-game LE Audio priority ("48k" or "96k"). */
    var lastNonGameLePriority: String = QleaPriority.LOSSLESS_48.key
    /** Last selected Auto and Lock LE quality modes, preserved across mode toggles and restarts. */
    var lastAutoLeQuality: QleaQuality = QleaQuality.DEFAULT
    var lastLockLeQuality: QleaQuality = QleaQuality.LOCK5
    private var prefsLoaded = false

    private fun ensurePrefsLoaded() {
        if (prefsLoaded || !::app.isInitialized) return
        prefsLoaded = true
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPrio = QleaPriority.parse(prefs.getString(KEY_LAST_LE_PRIORITY, null))
        if (savedPrio != null && savedPrio.isAptx) lastNonGameLePriority = savedPrio.key
        QleaQuality.parse(prefs.getString(KEY_LAST_AUTO_QUALITY, null))?.takeIf { !it.locked }?.let {
            lastAutoLeQuality = it
        }
        QleaQuality.parse(prefs.getString(KEY_LAST_LOCK_QUALITY, null))?.takeIf { it.locked }?.let {
            lastLockLeQuality = it
        }
    }

    /** Remembers [priority] when it is an aptX LE format, so turning Game mode off restores it. */
    fun rememberLeFormat(priority: String) {
        val parsed = QleaPriority.parse(priority) ?: return
        if (!parsed.isAptx) return
        if (lastNonGameLePriority != parsed.key) {
            lastNonGameLePriority = parsed.key
            if (::app.isInitialized) {
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_LE_PRIORITY, parsed.key)
                    .apply()
            }
        }
    }

    /** Remembers the last chosen Auto or Lock [QleaQuality] so toggling modes restores it. */
    fun rememberLeQuality(quality: QleaQuality) {
        ensurePrefsLoaded()
        if (quality.locked) {
            if (lastLockLeQuality != quality) {
                lastLockLeQuality = quality
                if (::app.isInitialized) {
                    app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_LOCK_QUALITY, quality.key)
                        .apply()
                }
            }
        } else {
            if (lastAutoLeQuality != quality) {
                lastAutoLeQuality = quality
                if (::app.isInitialized) {
                    app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_AUTO_QUALITY, quality.key)
                        .apply()
                }
            }
        }
    }

    private var pendingLePriority: QleaPriority? = null
    private var pendingLeQuality: QleaQuality? = null
    private var pendingLeLatency: dev.shizuka.galaxy.core.QleaLatency? = null

    fun setLePriority(priority: QleaPriority, onError: (() -> Unit)? = null) {
        val current = pendingLePriority ?: last?.lePriorityEnum
        if (priority == current) return
        pendingLePriority = priority
        request(
            Busy.LE_PRIORITY,
            *ShizukaClient.lePriorityArgs(priority),
            onError = {
                if (pendingLePriority == priority) pendingLePriority = null
                onError?.invoke()
            },
        ) {
            if (pendingLePriority == priority) pendingLePriority = null
            if (priority.isAptx) rememberLeFormat(priority.key)
            refresh()
            null
        }
    }

    fun setLeQuality(quality: QleaQuality, done: (JSONObject) -> String?) {
        val current = pendingLeQuality ?: last?.leQuality
        if (quality == current) return
        pendingLeQuality = quality
        request(
            Busy.LE_QUALITY,
            *ShizukaClient.leQualityArgs(quality),
            onError = { if (pendingLeQuality == quality) pendingLeQuality = null },
        ) { answer ->
            if (pendingLeQuality == quality) pendingLeQuality = null
            rememberLeQuality(quality)
            refresh()
            done(answer)
        }
    }

    fun setLeLatency(latency: dev.shizuka.galaxy.core.QleaLatency, done: (JSONObject) -> String?) {
        val current = pendingLeLatency ?: last?.leLatency
        if (latency == current) return
        pendingLeLatency = latency
        request(
            Busy.LE_LATENCY,
            *ShizukaClient.leLatencyArgs(latency),
            onError = { if (pendingLeLatency == latency) pendingLeLatency = null },
        ) { answer ->
            if (pendingLeLatency == latency) pendingLeLatency = null
            refresh()
            done(answer)
        }
    }

    fun restartLeStream(done: (JSONObject) -> String?) {
        request(Busy.LE_RESTART, *ShizukaClient.leRestartArgs()) { answer ->
            refresh()
            done(answer)
        }
    }

    fun switchTransport(target: String, address: String) {
        request(Busy.LE_CONNECTION, *ShizukaClient.transportArgs(target, address)) { null }
    }

    /** The last frame, or null before the first one and while the module cannot be reached. */
    var last: Now? = null
        private set
    private var unreachable = false
    private var reportedSwitch = 0L
    private var watchRetryDelayMs = POLL_MS

    @Volatile private var watchProcess: Process? = null
    @Volatile private var watchThread: Thread? = null
    private val retryWatch = Runnable { if (listeners.isNotEmpty()) startWatch() }
    private val stopWatch = Runnable { stopWatchNow() }

    fun subscribe(context: Context, l: Listener) {
        app = context.applicationContext
        ensurePrefsLoaded()
        listeners += l
        watchRetryDelayMs = POLL_MS
        main.removeCallbacks(stopWatch)
        startWatch()
        when {
            last != null -> l.onStatus(last)
            unreachable -> l.onStatus(null)
        }
    }

    fun unsubscribe(l: Listener) {
        listeners -= l
        // Another screen usually subscribes right after (moving between screens).
        if (listeners.isEmpty()) main.postDelayed(stopWatch, 1500)
    }

    /** Draws the last frame again on every screen, e.g. after [busy] changed. */
    fun redraw() = publish(last)

    private fun publish(now: Now?) {
        last = now
        unreachable = now == null
        now?.let(::reportFailedSwitch)
        for (l in listeners.toList()) l.onStatus(now)
    }

    fun refresh() {
        io.execute {
            val status = runCatching { ShizukaClient.readStatus(observe = true) }
            main.post { publish(status.getOrNull()?.let(::Now)) }
        }
    }

    /**
     * Runs a CLI request (it may restart Bluetooth and take a while) with [key]
     * marked busy, then shows [done]'s message, or the helper's reason on failure.
     */
    fun request(
        key: String,
        vararg args: String,
        onError: (() -> Unit)? = null,
        done: (JSONObject) -> String?,
    ) {
        watchRetryDelayMs = POLL_MS
        busyCounts[key] = (busyCounts[key] ?: 0) + 1
        redraw()
        io.execute {
            val answer = runCatching { RootShell.shizukaJson(*args) }
            main.post {
                val left = (busyCounts[key] ?: 0) - 1
                if (left > 0) busyCounts[key] = left else busyCounts.remove(key)
                val message = answer.fold(done) {
                    onError?.invoke()
                    app.getString(R.string.request_failed, FeatureLabels.humanize(app, it.message ?: it.toString()))
                }
                message?.let { Toasts.show(app, it) }
                redraw()
                if (watchProcess == null) refresh()
            }
        }
    }

    /** Runs [block] off the main thread (one at a time with the requests). */
    fun background(block: () -> Unit) = io.execute(block)

    /** A codec switch that Android did not apply is reported once, on whichever screen is open. */
    private fun reportFailedSwitch(n: Now) {
        val sw = n.codecSwitch ?: return
        val at = sw.optLong("requested_ms")
        if (sw.stringOrNull("state") != "failed" || at == reportedSwitch || System.currentTimeMillis() - at > 60_000) return
        reportedSwitch = at
        Toasts.show(app, app.getString(R.string.mode_switch_failed, A2dpCodecs.targetLabel(app, sw)))
    }

    private val watchLock = Any()
    private var watchGen = 0L

    private fun startWatch() {
        main.removeCallbacks(retryWatch)
        val gen: Long
        val t: Thread
        synchronized(watchLock) {
            if (watchThread?.isAlive == true) return
            gen = ++watchGen
            t = Thread({
                var gotFrame = false
                var p: Process? = null
                try {
                    p = RootShell.start("--json", "status", "--observe", "--watch")
                    val stillCurrent = synchronized(watchLock) {
                        if (watchGen != gen) {
                            false
                        } else {
                            watchProcess = p
                            true
                        }
                    }
                    if (!stillCurrent) return@Thread
                    val proc = p
                    Thread({
                        runCatching {
                            proc.errorStream.use { s ->
                                val buf = ByteArray(1024)
                                while (s.read(buf) != -1) Unit
                            }
                        }
                    }, "status-watch-err").apply {
                        isDaemon = true
                        start()
                    }
                    // Keep p.outputStream open so CliMain.watchStatus() stays alive until stopWatchNow() closes it.
                    val startedMs = android.os.SystemClock.elapsedRealtime()
                    p.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (synchronized(watchLock) { watchGen != gen }) break
                            val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                            gotFrame = true
                            main.post {
                                if (synchronized(watchLock) { watchGen == gen }) publish(Now(obj))
                            }
                        }
                    }
                    p.waitFor()
                    val longLived = gotFrame && (android.os.SystemClock.elapsedRealtime() - startedMs >= 5_000L)
                    if (longLived) {
                        main.post {
                            if (synchronized(watchLock) { watchGen == gen }) watchRetryDelayMs = POLL_MS
                        }
                    }
                } catch (_: Throwable) {
                    // Handled below if still active.
                } finally {
                    closeProcess(p)
                    val isCurrent = synchronized(watchLock) {
                        if (watchProcess === p) watchProcess = null
                        val cur = watchGen == gen
                        if (cur) watchThread = null
                        cur
                    }
                    if (isCurrent) {
                        main.post {
                            if (synchronized(watchLock) { watchGen != gen }) return@post
                            if (!gotFrame) publish(null)
                            if (listeners.isNotEmpty()) {
                                val delay = watchRetryDelayMs
                                watchRetryDelayMs = (watchRetryDelayMs * 2).coerceAtMost(MAX_RETRY_MS)
                                main.postDelayed(retryWatch, delay)
                            }
                        }
                    }
                }
            }, "status-watch").apply { isDaemon = true }
            watchThread = t
        }
        t.start()
    }

    private fun stopWatchNow() {
        main.removeCallbacks(retryWatch)
        val p = synchronized(watchLock) {
            watchGen++
            val proc = watchProcess
            watchProcess = null
            watchThread = null
            proc
        }
        if (p != null) {
            Thread({ closeProcess(p) }, "status-watch-stop").apply { isDaemon = true }.start()
        }
    }

    private fun closeProcess(p: Process?) {
        if (p == null) return
        runCatching { p.outputStream.close() }
        runCatching { p.inputStream.close() }
        runCatching { p.errorStream.close() }
        runCatching { p.destroyForcibly() }
    }

    private const val POLL_MS = 2000L
    private const val MAX_RETRY_MS = 30_000L
    private const val PREFS_NAME = "shizuka_ui"
    private const val KEY_LAST_LE_PRIORITY = "last_non_game_le_priority"
    private const val KEY_LAST_AUTO_QUALITY = "last_auto_le_quality"
    private const val KEY_LAST_LOCK_QUALITY = "last_lock_le_quality"
}
