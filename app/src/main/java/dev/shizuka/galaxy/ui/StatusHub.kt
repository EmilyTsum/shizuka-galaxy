// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.shizuka.galaxy.R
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
    fun feature(key: String): JSONObject? = h?.optJSONObject("features")?.optJSONObject(key)
    fun phase(key: String): String = feature(key)?.stringOrNull("phase") ?: "off"
    /** aptX Adaptive LE is on and applied, so its LE settings matter. */
    val qleaOn = feature("qlea")?.let { it.stringOrNull("phase") != "off" && !it.optBoolean("pending_apply") } == true
    val lePriority: String = qlea?.stringOrNull("priority") ?: "48k"
    val leGameMode: Boolean = qleaOn && lePriority == "lc3_ll"
    val leUsesAptx: Boolean = qleaOn && (lePriority == "48k" || lePriority == "96k")
    val connected = dev != null || leDev != null
    val streaming = link?.optBoolean("active") == true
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
        const val LE_PRIORITY = "le-priority"
        const val LE_QUALITY = "le-quality"
        const val LE_CONNECTION = "le-connection"
        fun feature(key: String) = "feature-$key"
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val io = Executors.newSingleThreadExecutor { Thread(it, "shizuka-requests").apply { isDaemon = true } }
    private val listeners = LinkedHashSet<Listener>()
    private lateinit var app: Context

    /** Requests in flight (see [Busy]). */
    val busy = mutableSetOf<String>()
    val leBusy get() = busy.any { it.startsWith("le-") }
    /** Last non-game LE Audio priority ("48k" or "96k"), restored when Game mode is turned off. */
    var lastNonGameLePriority: String = "48k"
    private var prefsLoaded = false
    private var pendingLeGameMode: Boolean? = null
    private var pendingLeGameModeUntil = 0L

    private fun ensurePrefsLoaded() {
        if (prefsLoaded || !::app.isInitialized) return
        prefsLoaded = true
        val saved = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_LE_PRIORITY, null)
        if (saved == "48k" || saved == "96k") lastNonGameLePriority = saved
    }

    /** Remembers [priority] when it is an aptX LE format, so turning Game mode off restores it. */
    fun rememberLeFormat(priority: String) {
        if (priority != "48k" && priority != "96k") return
        if (lastNonGameLePriority != priority) {
            lastNonGameLePriority = priority
            if (::app.isInitialized) {
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_LE_PRIORITY, priority)
                    .apply()
            }
        }
    }

    /** Effective LE Audio Game mode state, holding a recent optimistic toggle until the daemon catches up. */
    fun holdLeGameMode(n: Now): Boolean {
        val pending = pendingLeGameMode ?: return n.leGameMode
        val working = Busy.LE_PRIORITY in busy
        if (n.leGameMode == pending || (!working && SystemClock.elapsedRealtime() >= pendingLeGameModeUntil)) {
            pendingLeGameMode = null
            return n.leGameMode
        }
        return pending
    }

    fun clearLeGameModeHold() {
        pendingLeGameMode = null
    }

    /** Switches LE Audio Game mode (LC3 7.5 ms low latency) on or off; returns true if a request was sent. */
    fun toggleLeGameMode(enabled: Boolean, onError: (() -> Unit)? = null): Boolean {
        ensurePrefsLoaded()
        val current = last?.lePriority ?: "48k"
        rememberLeFormat(current)
        val next = if (enabled) "lc3_ll" else lastNonGameLePriority
        if (next == current) {
            pendingLeGameMode = null
            return false
        }
        pendingLeGameMode = enabled
        pendingLeGameModeUntil = SystemClock.elapsedRealtime() + OPTIMISTIC_HOLD_MS
        request(
            Busy.LE_PRIORITY,
            "qlea", "priority", next,
            onError = {
                pendingLeGameMode = null
                onError?.invoke()
            },
        ) {
            refresh()
            null
        }
        return true
    }

    /** The last frame, or null before the first one and while the module cannot be reached. */
    var last: Now? = null
        private set
    private var unreachable = false
    private var reportedSwitch = 0L

    @Volatile private var watchProcess: Process? = null
    @Volatile private var watchThread: Thread? = null
    private val retryWatch = Runnable { if (listeners.isNotEmpty()) startWatch() }
    private val stopWatch = Runnable { stopWatchNow() }

    fun subscribe(context: Context, l: Listener) {
        app = context.applicationContext
        ensurePrefsLoaded()
        listeners += l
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
            val status = runCatching { RootShell.shizukaJson("status", "--observe") }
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
        busy += key
        redraw()
        io.execute {
            val answer = runCatching { RootShell.shizukaJson(*args) }
            main.post {
                busy -= key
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

    private fun startWatch() {
        main.removeCallbacks(retryWatch)
        if (watchThread?.isAlive == true) return
        val t = Thread({
            var gotFrame = false
            var p: Process? = null
            try {
                p = RootShell.start("--json", "status", "--observe", "--watch")
                if (watchThread !== Thread.currentThread()) return@Thread
                watchProcess = p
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
                p.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (watchThread !== Thread.currentThread()) break
                        val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                        gotFrame = true
                        main.post { publish(Now(obj)) }
                    }
                }
                p.waitFor()
            } catch (_: Throwable) {
                // Handled below if still active.
            } finally {
                runCatching { p?.outputStream?.close() }
                runCatching { p?.inputStream?.close() }
                runCatching { p?.errorStream?.close() }
                p?.destroyForcibly()
                if (watchProcess === p) watchProcess = null
                if (watchThread === Thread.currentThread()) {
                    watchThread = null
                    main.post {
                        if (!gotFrame) publish(null)
                        if (listeners.isNotEmpty()) main.postDelayed(retryWatch, POLL_MS)
                    }
                }
            }
        }, "status-watch").apply { isDaemon = true }
        watchThread = t
        t.start()
    }

    private fun stopWatchNow() {
        main.removeCallbacks(retryWatch)
        val p = watchProcess
        watchProcess = null
        watchThread = null
        if (p != null) {
            runCatching { p.outputStream.close() }
            runCatching { p.inputStream.close() }
            runCatching { p.errorStream.close() }
            p.destroyForcibly()
        }
    }

    private const val POLL_MS = 2000L
    private const val OPTIMISTIC_HOLD_MS = 5000L
    private const val PREFS_NAME = "shizuka_ui"
    private const val KEY_LAST_LE_PRIORITY = "last_non_game_le_priority"
}
