// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import android.os.Handler
import android.os.Looper
import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.AcceptorRecovery
import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.CodecSwitch
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.core.QualityLockSettings
import dev.shizuka.galaxy.core.RootFiles
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resident root helper, started by the module's service.sh through app_process.
 *
 * Every second: read the active A2DP device's codec, pick its quality-lock
 * level from the settings (design #8, #9), write the HAL control file when it
 * changes, restart the A2DP stream when the open graph missed the setting
 * (#21, [GraphGuard]), and record the hook's SHZQL01 state (design #20) in
 * status.json.
 *
 * Features (patching, mounts, trial; #5-#7, #18) are applied by
 * [FeatureManager] on requests from the CLI, in the same loop.
 */
object HelperMain {
    private const val TICK_MS = 1000L
    private const val RECONNECT_MS = 5000L
    val STATUS_FILE = File(Paths.STATE_DIR, "status.json")

    private lateinit var handler: Handler
    private lateinit var profile: DeviceProfile
    private lateinit var controller: QualityLockController
    private lateinit var guard: GraphGuard
    private lateinit var liveLevel: LiveLevelUpdater
    private lateinit var switcher: CodecSwitch
    private lateinit var features: FeatureManager
    private lateinit var link: LinkObserver
    private var bridge: BluetoothBridge? = null
    private var settings = QualityLockSettings(emptyMap())
    private var settingsStamp = -1L
    private var lastStatus: String? = null
    private var hookPid = -1
    private var hookAddress: Long? = null
    private var lastConnectAttempt = Long.MIN_VALUE / 2
    private var pendingDecision: QualityLockController.Decision? = null
    private val acceptorRecovery = AcceptorRecovery()
    private var recoveringUntilMs = 0L
    @Volatile private var lastCodec: ActiveCodec? = null
    @Volatile private var lastDecision = QualityLockController.Decision(null, 0, 0)
    @Volatile private var lastHalPid: Int? = null
    @Volatile private var lastHook: QlockState? = null
    private val statusLock = Any()
    private val linkSampler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "link-sampler").apply { isDaemon = true } }
    private var fastLinkTask: ScheduledFuture<*>? = null
    private var lastPlayingMs = 0L
    private var notifyShown = false
    private var lastNotifyKey: String? = null
    private const val NOTIFY_GRACE_MS = 4_000L

    @JvmStatic
    fun main(args: Array<String>) {
        val moduleDir = File(args.firstOrNull() ?: Paths.MODULE_DIR)
        // One helper only: two would both mount and restart services.
        val lock = runCatching {
            File(Paths.STATE_DIR).mkdirs()
            FileOutputStream(File(Paths.STATE_DIR, "helper.lock")).channel.tryLock()
        }.getOrNull()
        if (lock == null) {
            log("another shizuka-helper is running; exiting")
            return
        }
        log("shizuka-helper ${BuildConfig.VERSION_NAME} started (module=$moduleDir)")
        // app_process's default handler reports a crash to ActivityManager,
        // which has no app record for us and files it as a system_server
        // crash (One UI then shows "Serious software issue"). Log and exit.
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { log("helper crashed in ${t.name}: ${e.stackTraceToString()}") }
            Runtime.getRuntime().halt(1)
        }
        Looper.prepareMainLooper()
        handler = Handler(Looper.getMainLooper())
        profile = DeviceProfile.detect(moduleDir) ?: run {
            log("no device profile matches this device; quality lock stays off")
            Looper.loop()
            return
        }
        log("device profile ${profile.id}")
        controller = QualityLockController(profile)
        guard = GraphGuard(profile)
        liveLevel = LiveLevelUpdater(moduleDir)
        switcher = CodecSwitch(profile)
        features = FeatureManager(
            listOf(
                QualityLockFeature(moduleDir, profile), AptxFeature(moduleDir, profile),
                QhsFeature(moduleDir, profile, ::adapter), ControllerFwFeature(moduleDir, profile, ::adapter),
            ),
            ::log,
            otherRequest = ::codecRequest,
        )
        link = LinkObserver(moduleDir, ::log, ControllerRssi(::adapter))
        runCatching { features.reconcile() }.onFailure { log("feature reconcile failed: $it") }
        handler.post(::tick)
        Looper.loop()
    }

    /** Exit code asking service.sh to start a fresh helper. */
    const val EXIT_RESTART = 75
    private var systemServer: Int? = null

    private fun tick() {
        // After a soft reboot (some temporary-root setups do one at every boot)
        // our Binder connections are dead and ActivityThread cannot be set up
        // twice: exit and let service.sh start a fresh helper.
        val ss = Sys.pidsOf("system_server").firstOrNull()
        if (systemServer == null) systemServer = ss
        if (ss != null && ss != systemServer) {
            log("system_server restarted ($systemServer -> $ss); restarting the helper")
            System.exit(EXIT_RESTART)
        }
        try {
            features.tick()
        } catch (t: Throwable) {
            log("feature tick failed: $t")
        }
        runCatching { link.tick() }.onFailure { log("link tick failed: $it") }
        if (link.isAppObserving() && fastLinkTask == null) {
            fastLinkTask = linkSampler.scheduleAtFixedRate(::fastLinkTick, 0L, LinkObserver.SAMPLE_MS, TimeUnit.MILLISECONDS)
        } else if (!link.isAppObserving() && fastLinkTask != null) {
            fastLinkTask?.cancel(false)
            fastLinkTask = null
        }
        try {
            val now = Sys.elapsedMs()
            val b = bridge ?: if (now - lastConnectAttempt < RECONNECT_MS) null else {
                lastConnectAttempt = now
                runCatching { BluetoothBridge.connect() }
                    .onFailure { log("bluetooth not ready: ${it.message}") }
                    .getOrNull()?.also { bridge = it }
            }
            if (b == null) {
                lastCodec = null; lastDecision = QualityLockController.Decision(null, 0, 0); lastHalPid = null; lastHook = null
                updateStatusNotification(now, null, lastDecision, null)
                writeStatus(null, lastDecision, null, null)
                handler.postDelayed(::tick, TICK_MS)
                return
            }
            b.ensureProxy()
            val codec = runCatching { b.activeCodec() }.getOrElse { log("codec read failed: ${it.message}"); null }
            if (switcher.state != CodecSwitch.State.PENDING && A2dpRestart.phoneState() == 0 && acceptorRecovery.step(codec, now)) {
                log("codec: selectable codecs missing SBC on ${codec?.address}; refreshing optional codecs")
                recoveringUntilMs = now + 2_500L
                if (runCatching { b.setOptionalCodecs(false) }.getOrDefault(false)) {
                    handler.postDelayed({
                        runCatching { bridge?.setOptionalCodecs(true) }
                            .onFailure { log("codec: enableOptionalCodecs failed: ${it.message}") }
                    }, 800L)
                }
            }
            switcher.observe(codec, now)?.let {
                pendingDecision = null
                log("codec: switch to ${switcher.target} ${it.name.lowercase()}")
            }
            if (switcher.state != CodecSwitch.State.PENDING) pendingDecision = null
            reloadSettings()
            val decision = controller.decide(codec, settings)
            // Keep the pre-written target control line while a codec switch is in flight so
            // the audio HAL opens the new graph with the target rate code on the first try.
            val appliedDecision = pendingDecision ?: decision
            if (controller.apply(appliedDecision)) {
                val tag = if (pendingDecision != null) "pre-switch ${appliedDecision.mode?.key ?: "none"}" else appliedDecision.mode?.key ?: "none"
                log("control ${appliedDecision.line} ($tag, ${codec?.address ?: "no device"})")
            }
            val halPid = RootFiles.systemProperty("init.svc_debug_pid.${profile.audioHalService}").toIntOrNull()
            val hook = halPid?.let { readHook(it) }
            link.setDeviceAddress(codec?.address)
            link.setFeedbackCut(decision.level > 0 && hook?.initArmed == true)
            if (switcher.state != CodecSwitch.State.PENDING && now >= recoveringUntilMs) {
                when (guard.step(System.currentTimeMillis(), codec, decision, halPid, hook)) {
                    GraphGuard.Action.LIVE_UPDATE -> {
                        controller.apply(decision, force = true)
                        val res = liveLevel.apply(decision.level)
                        if (res.applied && halPid != null && hook != null) {
                            guard.recordLiveApplied(halPid, hook.inits, decision.level)
                            log("live level ${decision.level} applied (${res.detail})")
                        } else if (codec?.playing == true) {
                            if (A2dpRestart.phoneState() != 0) {
                                log("live level ${decision.level} failed (${res.detail}); in a call, not restarting")
                            } else if (guard.fallbackRestart()) {
                                val r = runCatching { A2dpRestart.restart() }
                                log("live level ${decision.level} failed (${res.detail}); stream restart " +
                                    r.fold({ "suspend ${it.first} resume ${it.second}" }, { "failed: ${it.message}" }))
                            }
                        } else {
                            log("live level ${decision.level} deferred (${res.detail}); idle, applies on next stream")
                        }
                    }
                    GraphGuard.Action.RESTART -> {
                        // Rewrite even if unchanged: the file may have been replaced behind our back.
                        controller.apply(decision, force = true)
                        val why = "armed=${hook?.initArmed} level=${hook?.initLevel} rate=${hook?.initRate}"
                        if (A2dpRestart.phoneState() != 0) {
                            log("graph missed control ${decision.line} ($why); in a call, not restarting")
                        } else {
                            val r = runCatching { A2dpRestart.restart() }
                            log("graph missed control ${decision.line} ($why); stream restart " +
                                r.fold({ "suspend ${it.first} resume ${it.second}" }, { "failed: ${it.message}" }))
                        }
                    }
                    GraphGuard.Action.GIVE_UP -> log("graph still misses control ${decision.line}; not restarting again")
                    GraphGuard.Action.NONE -> {}
                }
            }
            lastCodec = codec; lastDecision = decision; lastHalPid = halPid; lastHook = hook
            updateStatusNotification(now, codec, decision, hook)
            writeStatus(codec, decision, halPid, hook)
        } catch (t: Throwable) {
            log("tick failed: $t")
        }
        handler.postDelayed(::tick, TICK_MS)
    }

    /** Shows/updates the silent playback notification at 1 Hz only while playing and enabled. */
    private fun updateStatusNotification(
        now: Long,
        codec: ActiveCodec?,
        decision: QualityLockController.Decision,
        hook: QlockState?,
    ) {
        if (codec != null && codec.playing) lastPlayingMs = now
        val activePlayback = codec != null && (codec.playing || (lastPlayingMs > 0L && now - lastPlayingMs < NOTIFY_GRACE_MS))
        val want = settings.statusNotification && activePlayback
        link.setBackgroundWanted(want)
        if (!want) {
            if (notifyShown) {
                runCatching { AppBridge.clearStatusNotification() }
                notifyShown = false
                lastNotifyKey = null
            }
            return
        }
        val c = codec!!
        val l = link.statusJson()
        val level = l?.takeIf { !it.isNull("level") }?.optInt("level")
        val lossless = l?.optBoolean("lossless") == true
        val locked = decision.level > 0 && hook?.initArmed == true
        val bps = l?.takeIf { !it.isNull("bitrate_bps") }?.optLong("bitrate_bps")?.let { it / 1000 }
        val rssi = l?.takeIf { !it.isNull("rssi_dbm") }?.optInt("rssi_dbm") ?: link.controllerRssiDbm()
        val key = "${c.name}|${c.type}|${c.specific1}|${c.sampleRateHz}|$level|$lossless|$locked|${decision.level}|$bps|$rssi"
        if (notifyShown && key == lastNotifyKey) return
        runCatching {
            AppBridge.updateStatusNotification(
                deviceName = c.name, codecType = c.type, spec1 = c.specific1, rateHz = c.sampleRateHz,
                level = level, lossless = lossless, locked = locked, lockLevel = decision.level,
                bitrateKbps = bps, rssiDbm = rssi,
            )
            notifyShown = true
            lastNotifyKey = key
        }
    }

    /** Samples the link graph and flushes status.json at a steady 10 Hz off the main looper while the app is open. */
    private fun fastLinkTick() {
        if (!link.isAppObserving()) return
        runCatching {
            link.sampleOnce()
            writeStatus(lastCodec, lastDecision, lastHalPid, lastHook)
        }
    }

    /** "codec": select aptX Adaptive HQ/LL or Lossless at a rate and bit depth for the active device. */
    private fun codecRequest(req: JSONObject): JSONObject {
        val family = req.optString("family")
        val mode = req.optString("mode", "hq")
        val rate = req.optInt("sample_rate_hz")
        val bits = req.optInt("bits_per_sample")
        val answer = JSONObject()
        val b = bridge ?: return answer.put("ok", false).put("message", "Bluetooth is not connected yet")
        val target = CodecSwitch.Target(family, mode, rate, bits)
        (switcher.unsupported(target) ?: switcher.busy(Sys.elapsedMs()))?.let {
            log("codec: refused $target: $it")
            return answer.put("ok", false).put("message", it)
        }
        // Write the target codec's quality_lock control line BEFORE asking Android to
        // switch, so the HAL sees the right rate code immediately when reopening the graph
        // instead of hitting rate_mismatch and needing a second A2DP restart 3 s later.
        reloadSettings()
        val currentAddress = runCatching { b.activeCodec()?.address }.getOrNull()
        val targetDecision = currentAddress?.let { addr ->
            val targetType = if (family == "lossless") profile.losslessType else profile.adaptiveType
            val targetSpec1 = if (family == "adaptive") (if (mode == "ll") CodecSwitch.ADAPTIVE_LL else profile.adaptiveHq) else 0L
            controller.decide(ActiveCodec(addr, null, targetType, rate, bits, targetSpec1), settings)
        }
        if (targetDecision != null && controller.apply(targetDecision)) {
            log("control ${targetDecision.line} (pre-switch ${targetDecision.mode?.key ?: "none"}, $currentAddress)")
        }
        return runCatching { b.selectCodec(family, mode, rate, bits) }.fold(
            {
                pendingDecision = targetDecision
                switcher.requested(target, Sys.elapsedMs(), System.currentTimeMillis())
                log("codec: asked for $family $mode $rate/$bits")
                answer.put("ok", true).put("message", "asked Android for $family ${mode.uppercase()} ${rate} Hz / $bits bit")
            },
            {
                pendingDecision = null
                answer.put("ok", false).put("message", "codec selection failed: ${it.message}")
            },
        )
    }

    /** The shared Bluetooth connection's adapter, connecting if needed (main looper only). */
    private fun adapter(): BluetoothAdapter? = (bridge ?: runCatching { BluetoothBridge.connect() }.getOrNull()?.also { bridge = it })?.adapter

    private fun reloadSettings() {
        val f = QualityLockSettings.FILE
        val stamp = if (f.isFile) f.lastModified() xor f.length() else 0L
        if (stamp == settingsStamp) return
        settings = runCatching { QualityLockSettings.load() }.getOrElse {
            log("settings unreadable, keeping previous: ${it.message}")
            settings
        }
        settingsStamp = stamp
    }

    private fun writeStatus(codec: ActiveCodec?, decision: QualityLockController.Decision, halPid: Int?, hal: QlockState?) = synchronized(statusLock) {
        val json = JSONObject()
            .put("schema", 1)
            .put("profile", profile.id)
            .put("device", codec?.let {
                JSONObject().put("address", it.address).put("name", it.name ?: JSONObject.NULL)
                    .put("codec_type", it.type).put("sample_rate_hz", it.sampleRateHz)
                    .put("bits_per_sample", it.bitsPerSample).put("codec_specific1", it.specific1)
                    .put("choices", JSONArray(it.choices.map { c ->
                        JSONObject().put("family", c.family).put("sample_rates_hz", JSONArray(c.rates))
                            .put("bits_per_sample", JSONArray(c.bits))
                    }))
            } ?: JSONObject.NULL)
            .put("quality_lock", JSONObject()
                .put("mode", decision.mode?.key ?: JSONObject.NULL)
                .put("level", decision.level)
                .put("rate_code", decision.rateCode)
                .put("graph", guard.lastCheck.name.lowercase())
                .put("restarts", guard.restarts)
                .put("live_updates", guard.liveUpdates))
            .put("hal_pid", halPid ?: JSONObject.NULL)
            .put("hal_hook", hal?.toJson()?.apply { remove("last_change_ns"); remove("sequence") } ?: JSONObject.NULL)
            .put("features", features.statusJson())
            .put("link", link.statusJson() ?: JSONObject.NULL)
            .put("status_notification", settings.statusNotification)
            .put("codec_switch", switcher.toJson() ?: JSONObject.NULL)
        val text = json.toString()
        if (text == lastStatus) return@synchronized
        lastStatus = text
        json.put("updated_ms", System.currentTimeMillis())
        RootFiles.writeAtomic(STATUS_FILE, json.toString(2) + "\n", 0b110_000_000)
    }

    /** Locates the hook record once per HAL process, then reads it directly. */
    private fun readHook(pid: Int): QlockState? = runCatching {
        if (pid != hookPid || hookAddress == null) {
            hookPid = pid
            hookAddress = QlockState.locate(pid)
        }
        hookAddress?.let { QlockState.readAt(pid, it) } ?: run { hookAddress = null; null }
    }.getOrElse { hookAddress = null; null }

    private fun log(msg: String) = println("${System.currentTimeMillis()} $msg")
}
