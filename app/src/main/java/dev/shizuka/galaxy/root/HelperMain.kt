// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.system.Os
import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.AcceptorRecovery
import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.CodecSwitch
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.LockMode
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.core.QualityLockSettings
import dev.shizuka.galaxy.core.Requests.fail
import dev.shizuka.galaxy.core.Requests.ok
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.core.doubleOrNull
import dev.shizuka.galaxy.core.intOrNull
import dev.shizuka.galaxy.core.longOrNull
import dev.shizuka.galaxy.ui.CodecLabels
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.Locale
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
    private const val TRANSPORT_SWITCH_TIMEOUT_MS = 20_000L
    private const val AUTO_LOSSLESS_RESET_MS = 5_000L
    private const val AUTO_LOSSLESS_RETRY_MS = 15_000L
    private const val AUTO_LOSSLESS_MAX_ATTEMPTS = 3
    val STATUS_FILE = File(Paths.STATE_DIR, "status.json")

    internal data class TransportSwitchState(
        val address: String,
        val name: String?,
        val target: String,
        val state: String,
        val error: String? = null,
        val startedAtMs: Long = 0L,
        val updatedAtMs: Long = startedAtMs,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("address", address)
            .put("name", name ?: JSONObject.NULL)
            .put("target", target)
            .put("state", state)
            .put("error", error ?: JSONObject.NULL)
    }

    private data class StatusSnapshot(
        val codec: ActiveCodec? = null,
        val leDevice: Pair<String, String?>? = null,
        val decision: QualityLockController.Decision = QualityLockController.Decision(null, 0, 0),
        val halPid: Int? = null,
        val hook: QlockState? = null,
        val guardCheck: String = GraphGuard.Check.NONE.name.lowercase(Locale.ROOT),
        val guardRestarts: Int = 0,
        val guardLiveUpdates: Int = 0,
        val featuresJson: JSONObject = JSONObject(),
        val qleaPriority: String = QleaPriority.LOSSLESS_48.key,
        val qleaQuality: String = QleaQuality.DEFAULT.key,
        val qleaEffectiveQuality: String = QleaQuality.DEFAULT.key,
        val qleaLatency: String = dev.shizuka.galaxy.core.QleaLatency.DEFAULT.key,
        val statusNotification: Boolean = false,
        val autoLossless: Boolean = false,
        val codecSwitchJson: JSONObject? = null,
        val transportSwitchJson: JSONObject? = null,
        val recovering: Boolean = false,
    )

    // Keep strong references to helper.lock stream & lock so ART GC cannot release the lock.
    private var helperLockStream: FileOutputStream? = null
    private var helperLock: FileLock? = null

    private lateinit var handler: Handler
    private lateinit var profile: DeviceProfile
    private lateinit var controller: QualityLockController
    private lateinit var guard: GraphGuard
    private lateinit var liveLevel: LiveLevelUpdater
    private lateinit var switcher: CodecSwitch
    private lateinit var features: FeatureManager
    private lateinit var qleaFeature: QleaFeature
    private lateinit var link: LinkObserver
    private val anchorGuard = dev.shizuka.galaxy.core.QleaAnchorGuard()
    @Volatile private var bridge: BluetoothBridge? = null
    private var settings = QualityLockSettings(emptyMap())
    private var lastStatus: String? = null
    private var hookPid = -1
    private var hookAddress: Long? = null
    private var lastConnectAttempt = Long.MIN_VALUE / 2
    private var pendingDecision: QualityLockController.Decision? = null
    private var pendingModeOnlyRestart = false
    private var autoLosslessAddr: String? = null
    private var autoLosslessNullSince: Long? = null
    private var autoLosslessRetryAfterMs = 0L
    private var autoLosslessAttempts = 0
    private var autoLosslessFailAddr: String? = null
    private val acceptorRecovery = AcceptorRecovery()
    private var recoveringUntilMs = 0L
    private var transportSwitch: TransportSwitchState? = null
    private var lastQhsHciBtPid: Int? = null
    private var qhsCycledBtPid: Int? = null
    private var qhsHciAttemptBtPid: Int? = null
    private var qhsHciAttempts = 0
    private var qhsHciNextRetryMs = 0L
    private var pendingQhsReconnect: Runnable? = null
    private var pendingLeRestart: Runnable? = null
    private const val QHS_HCI_MAX_ATTEMPTS = 5
    private const val QHS_HCI_RETRY_MS = 5_000L
    private val lastStreamRestartMs = mutableMapOf<String, Long>()
    private const val STREAM_RESTART_COOLDOWN_MS = 1_500L
    @Volatile private var lastCodec: ActiveCodec? = null
    @Volatile private var lastLeDevice: Pair<String, String?>? = null
    @Volatile private var lastLePlaying = false
    @Volatile private var statusSnapshot = StatusSnapshot()
    private val statusLock = Any()
    private val linkSampler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "link-sampler").apply { isDaemon = true } }
    private var fastLinkTask: ScheduledFuture<*>? = null
    private var lastPlayingMs = 0L
    private var lastTransportKey: String? = null
    private var notifyShown = false
    private var startupNotifyCleared = false
    private var lastNotified: PlaybackStatus? = null
    private const val NOTIFY_GRACE_MS = 4_000L

    @JvmStatic
    fun main(args: Array<String>) {
        val moduleDir = File(args.firstOrNull() ?: Paths.MODULE_DIR)
        // One helper only: two would both mount and restart services.
        val lock = runCatching {
            File(Paths.STATE_DIR).mkdirs()
            val fos = FileOutputStream(File(Paths.STATE_DIR, "helper.lock"))
            val fl = fos.channel.tryLock()
            if (fl != null) {
                helperLockStream = fos
                helperLock = fl
            } else {
                runCatching { fos.close() }
            }
            fl
        }.getOrNull()
        if (lock == null) {
            log("another shizuka-helper is running; exiting")
            return
        }
        runCatching {
            RootFiles.writeAtomic(File(Paths.HELPER_PID), "${Os.getpid()}\n", 0b110_000_000)
        }.onFailure { log("failed to write ${Paths.HELPER_PID}: ${it.message}") }
        log("shizuka-helper ${BuildConfig.VERSION_NAME} started (module=$moduleDir, pid=${Os.getpid()})")
        // service.sh runs this on boot, but a soft reboot of system_server can restart
        // only the helper while the module APK is already newer. Ensure the installed
        // app follows the module without waiting for another full boot.
        Thread({
            runCatching {
                Thread.sleep(3_000)
                ensureModuleApkInstalled(moduleDir)
            }.onFailure { log("app auto-update failed: ${it.message}") }
        }, "app-auto-update").apply { isDaemon = true; start() }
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
            log("no device profile matches this device; exiting")
            System.exit(0)
            return
        }
        log("device profile ${profile.id}")
        controller = QualityLockController(profile)
        val gslNotifyOpen = runCatching {
            val j = JSONObject(profile.file(moduleDir, "gsl-quality-lock.json").readText())
            val targetPath = j.optString("target").ifEmpty { "/vendor/lib64/libar-gsl.so" }
            val stockFile = Sys.initView(targetPath)
            val resolved = if (stockFile.isFile) {
                runCatching { dev.shizuka.galaxy.patch.GslProfiles.parse(j.toString(), Sys.sha256(stockFile)) }.getOrNull()
            } else null
            resolved?.notifyOpen ?: j.optBoolean("notify_open", false)
        }.getOrDefault(false)
        guard = GraphGuard(profile, notifyOpen = gslNotifyOpen)
        liveLevel = LiveLevelUpdater(moduleDir, sidebands = gslNotifyOpen)
        switcher = CodecSwitch(profile)
        reloadSettings()
        qleaFeature = QleaFeature(
            moduleDir, profile, ::adapter,
            settingsProvider = { reloadSettings(); settings.qlea },
            controllerFwEnabled = {
                features.isFeatureEnabled(FeatureId.QHS) || features.isFeatureEnabled(FeatureId.CONTROLLER_FW)
            },
            log = ::log,
        )
        features = FeatureManager(
            listOf(
                QualityLockFeature(moduleDir, profile), AptxFeature(moduleDir, profile),
                QhsFeature(moduleDir, profile, ::adapter), ControllerFwFeature(moduleDir, profile, ::adapter),
                qleaFeature,
            ),
            ::log,
            otherRequest = ::handleOtherRequest,
        )
        // Never call BluetoothBridge.connect() from link-rssi thread: read bridge?.adapter only.
        link = LinkObserver(moduleDir, ::log, ControllerRssi { bridge?.adapter })
        runCatching { features.reconcile() }.onFailure { log("feature reconcile failed: $it") }
        if (features.isFeatureActive(FeatureId.QLEA)) {
            if (settings.qlea.priority.needsDspConfig) {
                runCatching { qleaFeature.syncDspConfigIfNeeded(settings.qlea.quality, settings.qlea.latency) }
                    .onFailure { log("qlea: startup aptxble-config.cfg sync failed: ${it.message}") }
            } else {
                runCatching { qleaFeature.removeDspConfig() }
                    .onFailure { log("qlea: startup aptxble-config.cfg cleanup failed: ${it.message}") }
            }
        }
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
        val ss = Sys.cachedPidOf("system_server")
        if (systemServer == null) systemServer = ss
        if (ss != null && ss != systemServer) {
            log("system_server restarted ($systemServer -> $ss); restarting the helper")
            fastLinkTask?.cancel(false)
            fastLinkTask = null
            runCatching { link.stop() }
            System.exit(EXIT_RESTART)
        }
        try {
            features.tick()
        } catch (t: Throwable) {
            log("feature tick failed: $t")
        }
        val expectAptx = !lastLePlaying || settings.qlea.priority.isAptx
        runCatching { link.tick(expectAptx = expectAptx) }.onFailure { log("link tick failed: $it") }
        val wantFast = link.isAppObserving() && link.isStreaming()
        if (wantFast && fastLinkTask == null) {
            fastLinkTask = linkSampler.scheduleAtFixedRate(::fastLinkTick, 0L, LinkObserver.SAMPLE_MS, TimeUnit.MILLISECONDS)
        } else if (!wantFast && fastLinkTask != null) {
            fastLinkTask?.cancel(false)
            fastLinkTask = null
        }
        try {
            val now = Sys.elapsedMs()
            val b = bridge ?: if (now - lastConnectAttempt < RECONNECT_MS) null else {
                lastConnectAttempt = now
                runCatching { BluetoothBridge.connect(::log) }
                    .onFailure { log("bluetooth not ready: ${it.message}") }
                    .getOrNull()?.also { bridge = it }
            }
            if (b == null) {
                resetQhsHciState()
                lastCodec = null
                lastLeDevice = null
                guard.reset()
                val emptyDecision = QualityLockController.Decision(null, 0, 0)
                lastLePlaying = false
                link.setStreaming(false)
                updateStatusNotification(now, null, emptyDecision, null)
                val snap = buildSnapshot(now, null, emptyDecision, null, null)
                statusSnapshot = snap
                writeStatus(snap)
                handler.postDelayed(::tick, TICK_MS)
                return
            }
            try {
                b.ensureProxy()
            } catch (t: Throwable) {
                if (isDeadBluetooth(t)) {
                    resetDeadBridge(b, t)
                    handler.postDelayed(::tick, TICK_MS)
                    return
                }
                throw t
            }
            maybeSendQhsHci(b, now)
            val prevLeDevice = lastLeDevice
            lastLeDevice = runCatching { b.activeLeAudioDevice() }
                .onFailure { if (isDeadBluetooth(it)) resetDeadBridge(b, it) }
                .getOrNull()
            if (prevLeDevice == null && lastLeDevice != null && qhsHciAttempts >= QHS_HCI_MAX_ATTEMPTS) {
                qhsHciAttempts = 0
                qhsHciNextRetryMs = 0L
            }
            val codec = runCatching { b.activeCodec() }.getOrElse {
                if (isDeadBluetooth(it)) {
                    resetDeadBridge(b, it)
                } else {
                    log("codec read failed: ${it.message}")
                }
                null
            }
            if (bridge == null) {
                resetQhsHciState()
                switcher.observe(null, now)
                pendingDecision = null
                pendingModeOnlyRestart = false
                lastCodec = null
                lastLeDevice = null
                guard.reset()
                val emptyDecision = QualityLockController.Decision(null, 0, 0)
                lastLePlaying = false
                link.setStreaming(false)
                updateStatusNotification(now, null, emptyDecision, null)
                val snap = buildSnapshot(now, null, emptyDecision, null, null)
                statusSnapshot = snap
                writeStatus(snap)
                handler.postDelayed(::tick, TICK_MS)
                return
            }
            updateTransportSwitch(now, codec, lastLeDevice)
            val inCall = StreamRestart.phoneState() != 0
            if (switcher.state != CodecSwitch.State.PENDING && !inCall &&
                acceptorRecovery.shouldRecover(codec, now, musicActive = b.musicActive())
            ) {
                val recoveryAddr = codec?.address
                log("codec: selectable codecs missing SBC on $recoveryAddr; refreshing optional codecs")
                if (recoveryAddr != null && runCatching { b.setOptionalCodecs(false) }.getOrDefault(false)) {
                    acceptorRecovery.markAttempted()
                    recoveringUntilMs = now + 2_500L
                    handler.postDelayed({
                        val activeAddr = runCatching { bridge?.activeCodec()?.address }.getOrNull()
                        if (activeAddr != null && !activeAddr.equals(recoveryAddr, ignoreCase = true)) {
                            log("codec: active device changed ($recoveryAddr -> $activeAddr); skipping enableOptionalCodecs")
                        } else {
                            runCatching { bridge?.setOptionalCodecs(true) }
                                .onFailure { log("codec: enableOptionalCodecs failed: ${it.message}") }
                        }
                    }, 800L)
                }
            }
            switcher.observe(codec, now)?.let {
                pendingDecision = null
                val needModeRestart = it == CodecSwitch.State.DONE && pendingModeOnlyRestart
                pendingModeOnlyRestart = false
                log("codec: switch to ${switcher.target} ${it.name.lowercase(Locale.ROOT)}")
                if (needModeRestart) {
                    // Let sehUpdateAudioConfiguration settle, then cycle A2dpSuspended so
                    // AudioFlinger/PAL leaves AUDIO_STATE_STANDBY and opens the new HQ/LL graph.
                    handler.postDelayed({
                        restartStream("codec: reopen A2DP after HQ/LL mode switch")
                    }, 500L)
                }
            }
            if (switcher.state != CodecSwitch.State.PENDING) {
                pendingDecision = null
                pendingModeOnlyRestart = false
            }
            reloadSettings()
            maybeAutoLossless(b, codec, now, inCall)
            val decision = controller.decide(codec, settings)
            // Keep the pre-written target control line while a codec switch is in flight so
            // the audio HAL opens the new graph with the target rate code on the first try.
            val appliedDecision = pendingDecision ?: decision
            if (controller.apply(appliedDecision)) {
                val tag = if (pendingDecision != null) "pre-switch ${appliedDecision.mode?.key ?: "none"}" else appliedDecision.mode?.key ?: "none"
                log("control ${appliedDecision.line} ($tag, ${codec?.address ?: "no device"})")
            }
            val halPid = RootFiles.systemProperty("init.svc_debug_pid.${profile.audioHalService}").toIntOrNull()
            // Avoid opening /proc/<hal>/mem or scanning /proc/<hal>/maps every second when idle or quality_lock is off.
            val needHook = halPid != null && features.isFeatureActive(FeatureId.QUALITY_LOCK) && (codec != null || link.isAppObserving())
            val hook = if (needHook) readHook(halPid!!) else null
            link.setDeviceAddress(codec?.address)
            link.setFeedbackCut(decision.level > 0 && hook?.initArmed == true)
            if (codec == null) {
                // Switching to LE Audio or disconnecting: clear stale A2DP graph status immediately.
                guard.reset()
            } else if (switcher.state != CodecSwitch.State.PENDING && now >= recoveringUntilMs) {
                when (guard.step(now, codec, decision, halPid, hook, inCall = inCall)) {
                    GraphGuard.Action.LIVE_UPDATE -> {
                        controller.apply(decision, force = true)
                        val res = liveLevel.apply(decision.level)
                        if (res.applied && halPid != null && hook != null) {
                            guard.recordLiveApplied(halPid, hook.inits, decision.level)
                            log("live level ${decision.level} applied (${res.detail})")
                        } else if (codec.playing) {
                            if (StreamRestart.phoneState() == 0 && guard.fallbackRestart()) {
                                restartStream("live level ${decision.level} failed (${res.detail})")
                            }
                        } else {
                            log("live level ${decision.level} deferred (${res.detail}); idle, applies on next stream")
                        }
                    }
                    GraphGuard.Action.RESTART -> {
                        // Rewrite even if unchanged: the file may have been replaced behind our back.
                        controller.apply(decision, force = true)
                        restartStream("graph missed control ${decision.line} " +
                            "(armed=${hook?.initArmed} level=${hook?.initLevel} rate=${hook?.initRate})")
                    }
                    GraphGuard.Action.GIVE_UP -> log("graph still misses control ${decision.line}; not restarting again")
                    GraphGuard.Action.NONE -> {}
                }
            }
            lastCodec = codec
            val lePlaying = codec == null && lastLeDevice != null && b.isLeAudioMusicPlaying()
            lastLePlaying = lePlaying
            link.setStreaming(codec?.playing == true || lePlaying)
            checkBadCisAnchor()
            updateStatusNotification(now, codec, decision, hook, lePlaying)
            val snap = buildSnapshot(now, codec, decision, halPid, hook)
            statusSnapshot = snap
            writeStatus(snap)
        } catch (t: Throwable) {
            if (isDeadBluetooth(t)) {
                bridge?.let { resetDeadBridge(it, t) }
            } else {
                log("tick failed: $t")
            }
        }
        handler.postDelayed(::tick, TICK_MS)
    }

    private fun isDeadBluetooth(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is DeadObjectException || cur is RemoteException) return true
            cur = cur.cause
        }
        return false
    }

    private fun resetDeadBridge(b: BluetoothBridge, t: Throwable) {
        log("bluetooth binder lost (${t.javaClass.simpleName}: ${t.message}); resetting bridge")
        if (bridge === b) bridge = null
        resetQhsHciState()
        transportSwitch?.takeIf { it.state == "pending" }?.let { ts ->
            val err = "Bluetooth binder lost"
            transportSwitch = ts.copy(state = "failed", error = err, updatedAtMs = Sys.elapsedMs())
            log("transport: switch to ${ts.target} failed (${ts.address}): $err")
        }
        runCatching { b.close() }
    }

    private fun updateTransportSwitch(now: Long, codec: ActiveCodec?, leDevice: Pair<String, String?>?) {
        val ts = transportSwitch ?: return
        if (ts.state != "pending") {
            val activeSame = codec?.address?.equals(ts.address, ignoreCase = true) == true ||
                leDevice?.first?.equals(ts.address, ignoreCase = true) == true
            val elapsedSinceUpdate = now - ts.updatedAtMs
            val ttl = if (ts.state == "done") 5_000L else 30_000L
            if (elapsedSinceUpdate >= ttl || (ts.state == "failed" && activeSame && elapsedSinceUpdate >= 5_000L)) {
                transportSwitch = null
            }
            return
        }
        when {
            ts.target == "le" && leDevice?.first?.equals(ts.address, ignoreCase = true) == true && codec == null -> {
                transportSwitch = ts.copy(name = leDevice.second ?: ts.name, state = "done", error = null, updatedAtMs = now)
                log("transport: switch to le done (${ts.address})")
            }
            ts.target == "a2dp" && codec?.address?.equals(ts.address, ignoreCase = true) == true -> {
                transportSwitch = ts.copy(name = codec.name ?: ts.name, state = "done", error = null, updatedAtMs = now)
                log("transport: switch to a2dp done (${ts.address})")
            }
            now - ts.startedAtMs >= TRANSPORT_SWITCH_TIMEOUT_MS -> {
                val err = "timed out waiting for ${ts.target}"
                transportSwitch = ts.copy(state = "failed", error = err, updatedAtMs = now)
                log("transport: switch to ${ts.target} failed (${ts.address}): $err")
            }
        }
    }

    /**
     * Shows/updates the silent playback notification at 1 Hz only while playing and enabled.
     * Over LE Audio (no A2DP codec) [lePlaying] says music is playing; the codec, level and
     * link then come from the QLEA encoder's log, or show plain "LE Audio" (e.g. LC3).
     */
    private fun updateStatusNotification(
        now: Long,
        codec: ActiveCodec?,
        decision: QualityLockController.Decision,
        hook: QlockState?,
        lePlaying: Boolean = false,
    ) {
        val leDevice = lastLeDevice.takeIf { codec == null }
        val transportKey = codec?.let { "a2dp:${it.address}" } ?: leDevice?.let { "le:${it.first}" }
        if (transportKey != lastTransportKey) {
            lastPlayingMs = 0L
            lastTransportKey = transportKey
        }
        val playing = codec?.playing == true || lePlaying
        if (playing) lastPlayingMs = now
        // Between tracks the stream pauses briefly: keep the notification for a few seconds.
        val recently = lastPlayingMs > 0L && now - lastPlayingMs < NOTIFY_GRACE_MS
        val want = settings.statusNotification && (codec != null || leDevice != null) && (playing || recently)
        link.setBackgroundWanted(want)
        if (!want) {
            if (notifyShown || !startupNotifyCleared) {
                val cleared = runCatching { AppBridge.clearStatusNotification() }.getOrDefault(false)
                if (cleared) {
                    startupNotifyCleared = true
                    notifyShown = false
                    lastNotified = null
                }
            }
            return
        }
        val l = link.statusJson()
        val status = if (codec != null) {
            PlaybackStatus(
                deviceName = codec.name, codecType = codec.type, spec1 = codec.specific1, rateHz = codec.sampleRateHz,
                level = l?.intOrNull("level"), lossless = l?.optBoolean("lossless") == true,
                locked = decision.level > 0 && hook?.initArmed == true, lockLevel = decision.level,
                bitrateKbps = l?.longOrNull("bitrate_bps")?.let { it / 1000 },
                rssiDbm = l?.intOrNull("rssi_dbm") ?: link.controllerRssiDbm(),
            )
        } else {
            val prev = lastNotified
            if (!lePlaying && l?.optJSONObject("qlea") == null && prev?.codecType == CodecLabels.QLEA) {
                prev
            } else {
                leStatus(leDevice!!.second, l)
            }
        }
        if (notifyShown && status == lastNotified) return
        val delivered = runCatching { AppBridge.updateStatusNotification(status) }.getOrDefault(false)
        if (delivered) {
            startupNotifyCleared = true
            notifyShown = true
            lastNotified = status
        }
    }

    /** LE Audio: aptX Adaptive LE's encoder state when it runs, LC3/LC3 LL when configured, else plain "LE Audio". */
    private fun leStatus(name: String?, l: JSONObject?): PlaybackStatus {
        val q = l?.optJSONObject("qlea")
        val lost = q?.optJSONArray("ears")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.doubleOrNull("lost_per_s") } }
            ?.takeIf { it.isNotEmpty() }?.sum()
        val prio = settings.qlea.priority
        val qleaActive = features.isFeatureActive(FeatureId.QLEA)
        val codecType = when {
            q != null -> CodecLabels.QLEA
            qleaActive && (prio == QleaPriority.LC3 || prio == QleaPriority.LC3_LL) -> 5 // LC3
            else -> CodecLabels.LE_AUDIO
        }
        val spec1 = if (codecType == 5 && prio == QleaPriority.LC3_LL) BluetoothBridge.ADAPTIVE_LL else 0L
        val effQuality = settings.qlea.effectiveQuality()
        val qleaLocked = codecType == CodecLabels.QLEA && effQuality.locked
        val roundedLost = lost?.let { Math.round(it * 10) / 10.0 }?.takeIf { it >= 0.05 }
        return PlaybackStatus(
            deviceName = name, codecType = codecType, spec1 = spec1,
            rateHz = q?.optInt("sample_rate_hz") ?: if (codecType == 5) 48000 else 0,
            level = q?.let { l.intOrNull("level") }, lossless = q != null && l.optBoolean("lossless"),
            locked = qleaLocked, lockLevel = if (qleaLocked) effQuality.maxQhs else 0,
            bitrateKbps = q?.let { l.longOrNull("bitrate_bps") }?.let { it / 1000 },
            rssiDbm = q?.let { l.intOrNull("rssi_dbm") },
            // Normalized so 0.0 vs null transitions do not resend the notification.
            lostPerS = roundedLost,
        )
    }

    /** Samples the link graph and flushes status.json at a steady 10 Hz off the main looper while streaming with the app open. */
    private fun fastLinkTick() {
        if (!link.isAppObserving() || !link.isStreaming()) return
        runCatching {
            link.sampleOnce()
            writeStatus(statusSnapshot)
        }
    }

    private fun cancelPendingQhsReconnect() {
        pendingQhsReconnect?.let { handler.removeCallbacks(it) }
        pendingQhsReconnect = null
    }

    private fun cancelPendingLeRestart() {
        pendingLeRestart?.let { handler.removeCallbacks(it) }
        pendingLeRestart = null
    }

    /**
     * Watches live bilateral QLEA telemetry for a stuck bad WCN7850 CIS anchor phase
     * (~55-67% retransmit and >= 8 pkt/s loss on both ears at strong RSSI >= -65 dBm) and
     * reopens the LE stream (rate-limited to 2 attempts per stream) to negotiate a clean anchor.
     */
    private fun checkBadCisAnchor() {
        val active = features.isFeatureActive(FeatureId.QLEA) &&
            settings.qlea.priority.isAptx &&
            lastLePlaying &&
            lastLeDevice != null &&
            lastCodec == null &&
            pendingLeRestart == null
        val snap = if (active) link.qleaHealthSnapshot() else null
        val attempt = anchorGuard.evaluate(snap, Sys.elapsedMs()) ?: return
        val reason = anchorGuard.lastReason?.label ?: "bad CIS anchor"
        val e0 = snap?.ear0
        val e1 = snap?.ear1
        fun fmt1(v: Double?): String = v?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "?"
        log(
            "qlea: $reason detected (rtx=${fmt1(e0?.retransmitPct)}/${fmt1(e1?.retransmitPct)}%, " +
                "lost=${fmt1(e0?.lostPerS)}/${fmt1(e1?.lostPerS)}/s, " +
                "unacked=${fmt1(e0?.unackedPerS)}/${fmt1(e1?.unackedPerS)}/s, " +
                "rssi=${e0?.rssiDbm}/${e1?.rssiDbm} dBm); reopening LE stream " +
                "(attempt $attempt/${dev.shizuka.galaxy.core.QleaAnchorGuard.MAX_RECOVERIES_PER_STREAM})",
        )
        restartLeStream("qlea: $reason recovery")
    }

    private fun resetQhsHciState() {
        cancelPendingQhsReconnect()
        cancelPendingLeRestart()
        lastQhsHciBtPid = null
        qhsCycledBtPid = null
        qhsHciAttemptBtPid = null
        qhsHciAttempts = 0
        qhsHciNextRetryMs = 0L
        qleaFeature.resetQhsHciCache()
    }

    /** Sends BTM_ConfigQHS (fc51 01 00/01/02 03) once per com.android.bluetooth lifetime when QLEA is active. */
    private fun maybeSendQhsHci(b: BluetoothBridge, now: Long) {
        val btPid = Sys.bluetoothPid()
        if (btPid == null || !b.adapter.isEnabled) {
            resetQhsHciState()
            return
        }
        if (!features.isFeatureActive(FeatureId.QLEA)) return
        if (!settings.qlea.priority.needsDspConfig) return
        if (btPid == lastQhsHciBtPid) return
        if (btPid != qhsHciAttemptBtPid) {
            qhsHciAttemptBtPid = btPid
            qhsHciAttempts = 0
            qhsHciNextRetryMs = 0L
        }
        if (qhsHciAttempts >= QHS_HCI_MAX_ATTEMPTS || now < qhsHciNextRetryMs) return
        qhsHciAttempts++
        val preConnectedLe = runCatching { b.activeLeAudioDevice()?.first }.getOrNull()
        val result = runCatching { qleaFeature.sendQhsEnableHci(b.adapter, btPid = btPid) }
            .onFailure { log("qlea: QHS HCI enable failed: ${it.message}") }
            .getOrDefault(QleaFeature.QhsHciResult.FAILED)
        when (result) {
            QleaFeature.QhsHciResult.FAILED -> {
                qhsHciNextRetryMs = now + QHS_HCI_RETRY_MS
                if (qhsHciAttempts >= QHS_HCI_MAX_ATTEMPTS) {
                    log("qlea: QHS HCI enable gave up after $QHS_HCI_MAX_ATTEMPTS attempts for btPid=$btPid")
                }
                return
            }
            QleaFeature.QhsHciResult.ALREADY_SENT,
            QleaFeature.QhsHciResult.SENT,
            -> {
                val latRes = runCatching { qleaFeature.applyLatencyHci(b.adapter, settings.qlea.latency, btPid = btPid) }
                    .onFailure { log("qlea: Tag 248 latency apply failed: ${it.message}") }
                    .getOrDefault(QleaFeature.QhsHciResult.FAILED)
                val dspOk = runCatching { qleaFeature.syncDspConfigIfNeeded(settings.qlea.quality, settings.qlea.latency) }
                    .onFailure { log("qlea: aptxble-config.cfg sync failed: ${it.message}") }
                    .isSuccess
                if (latRes != QleaFeature.QhsHciResult.FAILED && dspOk) {
                    lastQhsHciBtPid = btPid
                    qhsHciAttempts = 0
                    qhsHciNextRetryMs = 0L
                } else {
                    qhsHciNextRetryMs = now + QHS_HCI_RETRY_MS
                    if (qhsHciAttempts >= QHS_HCI_MAX_ATTEMPTS) {
                        log("qlea: post-QHS setup gave up after $QHS_HCI_MAX_ATTEMPTS attempts for btPid=$btPid")
                    }
                }
            }
        }
        // Only cycle when QHS HCI was actually sent AFTER the LE device was already connected
        // (not when QleaFeature.isLive() had ALREADY_SENT it before the earbuds connected).
        if (result == QleaFeature.QhsHciResult.SENT &&
            preConnectedLe != null && qhsCycledBtPid != btPid && StreamRestart.phoneState() == 0
        ) {
            qhsCycledBtPid = btPid
            log("qlea: $preConnectedLe connected before QHS HCI; cycling LE Audio once")
            val tsAtSchedule = transportSwitch?.startedAtMs
            if (b.disconnectLeAudio(preConnectedLe)) {
                cancelPendingQhsReconnect()
                val reconnectTask = Runnable {
                    pendingQhsReconnect = null
                    if (bridge?.adapter?.isEnabled == true && lastCodec == null &&
                        transportSwitch?.target != "a2dp" && transportSwitch?.startedAtMs == tsAtSchedule
                    ) {
                        runCatching { bridge?.connectLeAudio(preConnectedLe) }
                            .onFailure { log("qlea: reconnect LE Audio failed: ${it.message}") }
                    } else {
                        log("qlea: skipping delayed LE Audio reconnect for $preConnectedLe (state changed)")
                    }
                }
                pendingQhsReconnect = reconnectTask
                handler.postDelayed(reconnectTask, 2_500L)
            }
        }
    }

    private fun handleOtherRequest(req: JSONObject): JSONObject = when (req.optString("op")) {
        "codec" -> codecRequest(req)
        "codec_auto" -> codecAutoRequest(req)
        "qlea_config" -> qleaConfigRequest(req)
        "qlea_restart" -> qleaRestartRequest()
        "transport_policy" -> transportPolicyRequest(req)
        "hci_vendor" -> hciVendorRequest(req)
        "notify" -> notifyRequest(req)
        "lock" -> lockRequest(req)
        else -> fail("unknown request '${req.optString("op")}'")
    }

    private fun qleaRestartRequest(): JSONObject {
        if (!features.isFeatureActive(FeatureId.QLEA)) return fail("QLEA is not active")
        if (lastLeDevice == null || lastCodec != null) return fail("no LE Audio device connected")
        if (StreamRestart.phoneState() != 0) return fail("cannot reopen CIS during a call")
        if (bridge?.isLeAudioMusicPlaying() != true) return fail("LE Audio is not playing")
        anchorGuard.reset()
        return if (restartLeStream("manual: CIS reopen")) {
            ok("reopened LE Audio CIS stream")
        } else {
            fail("could not reopen LE Audio CIS stream")
        }
    }

    private fun hciVendorRequest(req: JSONObject): JSONObject {
        val a = adapter() ?: return fail("Bluetooth is not ready")
        val ocf = req.optInt("ocf", -1)
        if (ocf !in 0..0x3ff) return fail("invalid ocf")
        val hex = req.optString("hex")
        val payload = runCatching { dev.shizuka.galaxy.patch.QleaProfile.decodeHex(hex) }
            .getOrElse { return fail("invalid hex: ${it.message}") }
        return runCatching {
            val reply = HciVendor.command(a, ocf, payload, 3_000L)
            val replyHex = reply.toHex()
            ok(replyHex).put("reply", replyHex)
        }.getOrElse { fail("hci 0x${ocf.toString(16)} failed: ${it.message}") }
    }

    /**
     * "qlea_config": the LE codec priority (rebuilds the QLEA files, restarts
     * Bluetooth) and the LE quality (rewrites aptxble-config.cfg and, during LE
     * playback, restarts the stream so the new encoder reads it at once).
     */
    private fun qleaConfigRequest(req: JSONObject): JSONObject {
        reloadSettings()
        val cur = settings.qlea
        fun <T> field(key: String, parse: (String) -> T?, current: T): T? {
            if (!req.has(key) || req.isNull(key)) return current
            val s = req.opt(key) as? String ?: return null
            return parse(s)
        }
        val priority = field("priority", QleaPriority::parse, cur.priority)
            ?: return fail("invalid QLEA priority '${req.opt("priority")}'")
        // Legacy alias for "quality".
        val qualityKey = if (req.has("quality") && !req.isNull("quality")) "quality" else "qhs"
        val requestedQuality = field(qualityKey, QleaQuality::parse, cur.quality)
            ?: return fail("invalid QLEA quality '${req.opt(qualityKey)}'")
        val latency = field("latency", dev.shizuka.galaxy.core.QleaLatency::parse, cur.latency)
            ?: return fail("invalid QLEA latency '${req.opt("latency")}'")
        val next = cur.copy(priority = priority, quality = requestedQuality, latency = latency)
        val effQuality = next.effectiveQuality()
        val qualityCapped = effQuality != next.quality
        val priorityChanged = next.priority != cur.priority
        val qualityChanged = next.quality != cur.quality
        val latencyChanged = next.latency != cur.latency
        val effQualityChanged = effQuality != cur.effectiveQuality()
        if (features.isFeatureActive(FeatureId.QLEA) && priorityChanged && StreamRestart.phoneState() != 0) {
            return fail("cannot switch codec priority during a call")
        }
        saveSettings(settings.withQlea(next))
        if (!features.isFeatureActive(FeatureId.QLEA)) {
            return ok("QLEA settings saved (priority ${next.priority.key}, quality ${next.quality.key}, latency ${next.latency.key}); they apply when QLEA is on")
                .put("applied_now", false)
        }
        cancelPendingQhsReconnect()
        if (priorityChanged) {
            cancelPendingLeRestart()
            val res = features.reconfigure(FeatureId.QLEA, RestartPlan(bluetooth = true))
            if (!res.optBoolean("ok")) {
                saveSettings(settings.withQlea(cur))
                if (cur.priority.needsDspConfig) {
                    runCatching { qleaFeature.writeDspConfig(cur.quality, cur.latency) }
                } else {
                    runCatching { qleaFeature.removeDspConfig() }
                }
                resetQhsHciState()
                return res
            }
            // QleaFeature.isLive() attempted 0xFC51 and Tag 248 for the new Bluetooth PID;
            // only mark synced when both succeeded so transient failures still retry on tick().
            val newBtPid = Sys.bluetoothPid()
            if (qleaFeature.isHciSynced(newBtPid, next.latency)) {
                lastQhsHciBtPid = newBtPid
                qhsCycledBtPid = null
                qhsHciAttemptBtPid = newBtPid
                qhsHciAttempts = 0
                qhsHciNextRetryMs = 0L
            } else {
                lastQhsHciBtPid = null
                qhsCycledBtPid = null
                qhsHciAttemptBtPid = null
                qhsHciAttempts = 0
                qhsHciNextRetryMs = 0L
            }
            return ok("QLEA priority set to ${next.priority.key} (Bluetooth restarted)")
                .put("applied_now", true)
        }
        if (!qualityChanged && !latencyChanged) {
            return ok("QLEA settings unchanged").put("applied_now", false)
        }
        if (latencyChanged && adapter() == null) {
            saveSettings(settings.withQlea(cur))
            return fail("Bluetooth is not ready")
        }
        // Apply Tag 248 HCI BEFORE suspending LE Audio: Tag 248 takes effect on the next
        // LE_Create_CIS (on resume), and doing HCI outside whileSuspended avoids holding
        // LeAudioSuspended=true across up to ~19 s of HCI retries/rollback on timeout.
        if (latencyChanged) {
            val a = adapter()
            val hciRes = if (a != null) {
                qleaFeature.applyLatencyHci(a, next.latency, force = true)
            } else {
                QleaFeature.QhsHciResult.FAILED
            }
            if (hciRes == QleaFeature.QhsHciResult.FAILED) {
                saveSettings(settings.withQlea(cur))
                adapter()?.let { ad -> runCatching { qleaFeature.applyLatencyHci(ad, cur.latency, force = true) } }
                return fail("could not apply Tag 248 latency=${next.latency.key} via HCI 0xFC0B")
            }
        }
        var applyError: String? = null
        val applyDspConfig: () -> Unit = {
            runCatching {
                if (next.priority.needsDspConfig) qleaFeature.writeDspConfig(next.quality, next.latency)
                else qleaFeature.removeDspConfig()
            }
                .onFailure { applyError = "could not write aptxble-config.cfg: ${it.message}" }
            if (applyError == null) {
                log("qlea: aptxble-config.cfg set to ${effQuality.key}/${next.latency.key}" +
                    if (qualityCapped) " (requested ${next.quality.key})" else "")
            } else {
                saveSettings(settings.withQlea(cur))
                if (cur.priority.needsDspConfig) {
                    runCatching { qleaFeature.writeDspConfig(cur.quality, cur.latency) }
                } else {
                    runCatching { qleaFeature.removeDspConfig() }
                }
            }
        }
        val needsLiveRestart = effQualityChanged || latencyChanged
        val lePlayingAptx = needsLiveRestart && next.priority.isAptx &&
            lastLeDevice != null && lastCodec == null && bridge?.isLeAudioMusicPlaying() == true
        val appliedNow = if (lePlayingAptx) {
            restartLeStream("qlea: live config change during LE playback", whileSuspended = applyDspConfig)
        } else {
            applyDspConfig()
            false
        }
        if (applyError != null) {
            if (latencyChanged) {
                adapter()?.let { a -> runCatching { qleaFeature.applyLatencyHci(a, cur.latency, force = true) } }
            }
            return fail(applyError!!)
        }
        val capNote = if (qualityCapped) " (effective ${effQuality.key} while latency is ${next.latency.key})" else ""
        val label = when {
            latencyChanged && !qualityChanged -> "latency set to ${next.latency.key}$capNote"
            qualityChanged && !latencyChanged -> "quality set to ${next.quality.key}$capNote"
            else -> "quality set to ${next.quality.key}, latency set to ${next.latency.key}$capNote"
        }
        return if (appliedNow) {
            ok("QLEA $label (applied now)").put("applied_now", true)
        } else {
            ok("QLEA $label (applies when playback starts)").put("applied_now", false)
        }
    }

    private fun codecAutoRequest(req: JSONObject): JSONObject {
        if (!req.has("enabled")) return fail("missing 'enabled'")
        val enabled = req.optBoolean("enabled")
        reloadSettings()
        saveSettings(settings.withAutoLossless(enabled))
        autoLosslessAddr = null
        autoLosslessNullSince = null
        autoLosslessRetryAfterMs = 0L
        autoLosslessAttempts = 0
        autoLosslessFailAddr = null
        return ok("auto lossless: ${if (enabled) "on" else "off"}")
            .put("auto_lossless", enabled)
    }

    private fun notifyRequest(req: JSONObject): JSONObject {
        if (!req.has("enabled")) return fail("missing 'enabled'")
        val enabled = req.optBoolean("enabled")
        reloadSettings()
        saveSettings(settings.withStatusNotification(enabled))
        return ok("status notification: ${if (enabled) "on" else "off"}")
            .put("status_notification", enabled)
    }

    private fun lockRequest(req: JSONObject): JSONObject {
        val address = req.optString("address")
        if (address.isBlank()) return fail("missing 'address'")
        val mode = LockMode.parse(req.optString("mode"))
            ?: return fail("mode must be hq96, hq48 or lossless")
        val level = req.optInt("level", -1)
        if (level !in 0..5) return fail("level must be 0..5")
        val norm = QualityLockSettings.normalize(address)
        reloadSettings()
        saveSettings(settings.with(norm, mode, level))
        return ok("$norm ${mode.key} = $level")
            .put("address", norm).put("mode", mode.key).put("level", level)
    }

    /**
     * Reopens the LE Audio stream if it is playing, running [whileSuspended] after CIS teardown
     * settles and before resume. If called inside the restart cooldown, runs [whileSuspended]
     * immediately and schedules one coalesced deferred restart once the cooldown expires.
     */
    private fun restartLeStream(why: String, whileSuspended: (() -> Unit)? = null): Boolean {
        if (lastLeDevice == null || lastCodec != null || bridge?.isLeAudioMusicPlaying() != true) {
            whileSuspended?.invoke()
            return false
        }
        if (StreamRestart.phoneState() != 0) {
            whileSuspended?.invoke()
            log("$why; in a call, not restarting")
            return false
        }
        val now = Sys.elapsedMs()
        val last = lastStreamRestartMs[StreamRestart.LE_AUDIO]
        if (last != null && now - last < STREAM_RESTART_COOLDOWN_MS) {
            whileSuspended?.invoke()
            val delayMs = (STREAM_RESTART_COOLDOWN_MS - (now - last) + 50L).coerceAtLeast(100L)
            cancelPendingLeRestart()
            val task = Runnable {
                pendingLeRestart = null
                restartLeStream("deferred: $why")
            }
            pendingLeRestart = task
            handler.postDelayed(task, delayMs)
            log("$why; stream restart (${StreamRestart.LE_AUDIO}) cooled down, deferred by $delayMs ms")
            return true
        }
        cancelPendingLeRestart()
        return restartStream(why, StreamRestart.LE_AUDIO) {
            link.notifyQleaStreamRestart()
            whileSuspended?.invoke()
        }
    }

    /** Suspends and resumes the stream ([key]: A2DP or LE Audio) unless a call is on; logs [why] and the outcome. */
    private fun restartStream(
        why: String,
        key: String = StreamRestart.A2DP,
        whileSuspended: (() -> Unit)? = null,
    ): Boolean {
        if (StreamRestart.phoneState() != 0) {
            whileSuspended?.invoke()
            log("$why; in a call, not restarting")
            return false
        }
        val now = Sys.elapsedMs()
        val last = lastStreamRestartMs[key]
        if (last != null && now - last < STREAM_RESTART_COOLDOWN_MS) {
            whileSuspended?.invoke()
            log("$why; stream restart ($key) cooled down (${now - last} ms < $STREAM_RESTART_COOLDOWN_MS ms)")
            return false
        }
        lastStreamRestartMs[key] = now
        val r = runCatching { StreamRestart.restart(key = key, whileSuspended = whileSuspended) }
        log("$why; stream restart " + r.fold({ "suspend ${it.first} resume ${it.second}" }, { "failed: ${it.message}" }))
        return r.isSuccess
    }

    private fun transportPolicyRequest(req: JSONObject): JSONObject {
        val b = bridge ?: return fail("Bluetooth is not connected yet")
        b.ensureProxy()
        val preferLe = when (req.optString("mode").lowercase(Locale.ROOT)) {
            "le", "le_audio", "qlea" -> true
            "a2dp", "classic" -> false
            else -> return fail("transport mode must be 'le' or 'a2dp'")
        }
        val target = if (preferLe) "le" else "a2dp"
        val address = req.optString("address").ifEmpty { null }
            ?: lastLeDevice?.first
            ?: lastCodec?.address
            ?: return fail("no connected Bluetooth audio device")
        val normAddr = address.uppercase(Locale.ROOT)
        val name = lastLeDevice?.takeIf { it.first.equals(normAddr, ignoreCase = true) }?.second
            ?: lastCodec?.takeIf { it.address.equals(normAddr, ignoreCase = true) }?.name
            ?: b.deviceName(normAddr)
        if (preferLe && features.isFeatureActive(FeatureId.QLEA)) {
            runCatching { qleaFeature.sendQhsEnableHci(b.adapter, force = true) }
                .onFailure { log("transport: QHS HCI pre-apply failed: ${it.message}") }
            runCatching { qleaFeature.applyLatencyHci(b.adapter, settings.qlea.latency, force = true) }
                .onFailure { log("transport: Tag 248 latency pre-apply failed: ${it.message}") }
        }
        val now = Sys.elapsedMs()
        return runCatching { b.setTransportPolicy(normAddr, preferLe) }.fold(
            { msg ->
                transportSwitch = TransportSwitchState(normAddr, name, target, "pending", null, now)
                log("transport: $msg")
                ok(msg)
            },
            { e ->
                val err = e.message ?: e.toString()
                transportSwitch = TransportSwitchState(normAddr, name, target, "failed", err, now)
                fail("transport switch failed: $err")
            },
        )
    }

    /** "codec": select aptX Adaptive HQ/LL or Lossless at a rate and bit depth for the active device. */
    private fun codecRequest(req: JSONObject): JSONObject {
        val family = req.optString("family")
        val mode = req.optString("mode", "hq")
        val rate = req.optInt("sample_rate_hz")
        val bits = req.optInt("bits_per_sample")
        val b = bridge ?: return fail("Bluetooth is not connected yet")
        val target = CodecSwitch.Target(family, mode, rate, bits)
        return switchCodec(b, target).fold(::ok) { fail(it.message ?: it.toString()) }
    }

    /** Switches the active earbud to aptX Lossless once per connection when opt-in auto-lossless is on. */
    private fun maybeAutoLossless(b: BluetoothBridge, codec: ActiveCodec?, now: Long, inCall: Boolean) {
        if (!settings.autoLossless || !features.isFeatureActive(FeatureId.APTX)) {
            autoLosslessAddr = null
            autoLosslessNullSince = null
            autoLosslessRetryAfterMs = 0L
            autoLosslessAttempts = 0
            autoLosslessFailAddr = null
            return
        }
        if (codec == null) {
            // Wait out transient disconnects during a codec switch before forgetting the device.
            if (switcher.state != CodecSwitch.State.PENDING) {
                val since = autoLosslessNullSince ?: now.also { autoLosslessNullSince = it }
                if (now - since >= AUTO_LOSSLESS_RESET_MS) {
                    autoLosslessAddr = null
                    autoLosslessRetryAfterMs = 0L
                    autoLosslessAttempts = 0
                    autoLosslessFailAddr = null
                }
            }
            return
        }
        autoLosslessNullSince = null
        val addr = codec.address.uppercase(Locale.ROOT)
        if (addr == autoLosslessAddr) return
        if (addr != autoLosslessFailAddr) {
            autoLosslessFailAddr = null
            autoLosslessAttempts = 0
            autoLosslessRetryAfterMs = 0L
        }
        if (now < autoLosslessRetryAfterMs) return
        if (inCall) return
        val target = CodecSwitch.autoLosslessTarget(codec, profile.losslessType)
        if (target == null) {
            if (codec.type == profile.losslessType) autoLosslessAddr = addr
            return
        }
        if (switcher.busy(now) != null) return
        log("codec: auto lossless on ${codec.address}")
        switchCodec(b, target)
            .onSuccess {
                autoLosslessAddr = addr
                autoLosslessFailAddr = null
                autoLosslessAttempts = 0
                autoLosslessRetryAfterMs = 0L
            }
            .onFailure {
                autoLosslessFailAddr = addr
                autoLosslessAttempts++
                if (autoLosslessAttempts >= AUTO_LOSSLESS_MAX_ATTEMPTS) {
                    autoLosslessAddr = addr
                    log("codec: auto lossless gave up after $autoLosslessAttempts failures: ${it.message}")
                } else {
                    autoLosslessRetryAfterMs = now + AUTO_LOSSLESS_RETRY_MS
                    log("codec: auto lossless failed (attempt $autoLosslessAttempts/$AUTO_LOSSLESS_MAX_ATTEMPTS): ${it.message}")
                }
            }
    }

    private fun switchCodec(b: BluetoothBridge, target: CodecSwitch.Target): Result<String> {
        (switcher.unsupported(target) ?: switcher.busy(Sys.elapsedMs()))?.let {
            log("codec: refused $target: $it")
            return Result.failure(IllegalStateException(it))
        }
        // Write the target codec's quality_lock control line BEFORE asking Android to
        // switch, so the HAL sees the right rate code immediately when reopening the graph
        // instead of hitting rate_mismatch and needing a second A2DP restart 3 s later.
        reloadSettings()
        val currentCodec = runCatching { b.activeCodec() }.getOrNull()
        val modeOnlySwitch = switcher.isModeOnlyChange(currentCodec, target)
        val currentAddress = currentCodec?.address
        val targetDecision = currentAddress?.let { addr ->
            val targetType = if (target.family == "lossless") profile.losslessType else profile.adaptiveType
            val targetSpec1 = if (target.family == "adaptive") (if (target.mode == "ll") CodecSwitch.ADAPTIVE_LL else profile.adaptiveHq) else 0L
            controller.decide(ActiveCodec(addr, null, targetType, target.rateHz, target.bits, targetSpec1), settings)
        }
        if (targetDecision != null && controller.apply(targetDecision)) {
            log("control ${targetDecision.line} (pre-switch ${targetDecision.mode?.key ?: "none"}, $currentAddress)")
        }
        return runCatching { b.selectCodec(target.family, target.mode, target.rateHz, target.bits) }.fold(
            {
                pendingDecision = targetDecision
                pendingModeOnlyRestart = modeOnlySwitch
                switcher.requested(target, Sys.elapsedMs(), System.currentTimeMillis(), currentAddress)
                log("codec: asked for ${target.family} ${target.mode} ${target.rateHz}/${target.bits}")
                Result.success("asked Android for ${target.family} ${target.mode.uppercase(Locale.ROOT)} ${target.rateHz} Hz / ${target.bits} bit")
            },
            {
                pendingDecision = null
                pendingModeOnlyRestart = false
                Result.failure(IllegalStateException("codec selection failed: ${it.message}"))
            },
        )
    }

    /** The shared Bluetooth connection's adapter, connecting if needed (main looper only). */
    private fun adapter(): BluetoothAdapter? = (bridge ?: runCatching { BluetoothBridge.connect(::log) }.getOrNull()?.also { bridge = it })?.adapter

    private var settingsStamp = ""

    private fun settingsFileStamp(): String = QualityLockSettings.FILE.let { f ->
        if (!f.isFile) "" else runCatching { Sys.sha256(f) }.getOrElse { "${f.lastModified()}:${f.length()}" }
    }

    private fun saveSettings(s: QualityLockSettings) {
        settings = s
        File(Paths.STATE_DIR).mkdirs()
        RandomAccessFile(File(Paths.STATE_DIR, "settings.lock"), "rw").use { raf ->
            raf.channel.lock().use {
                QualityLockSettings.save(s)
            }
        }
        settingsStamp = settingsFileStamp()
    }

    private fun reloadSettings() {
        val stamp = settingsFileStamp()
        if (stamp == settingsStamp) return
        settings = runCatching { QualityLockSettings.load() }.getOrElse {
            log("settings unreadable, keeping previous: ${it.message}")
            settings
        }
        settingsStamp = stamp
    }

    /** Captures all main-looper state into an immutable snapshot so [fastLinkTick] never races mutable maps/sets. */
    private fun buildSnapshot(
        now: Long,
        codec: ActiveCodec?,
        decision: QualityLockController.Decision,
        halPid: Int?,
        hal: QlockState?,
    ): StatusSnapshot = StatusSnapshot(
        codec = codec,
        leDevice = lastLeDevice,
        decision = decision,
        halPid = halPid,
        hook = hal,
        guardCheck = guard.lastCheck.name.lowercase(Locale.ROOT),
        guardRestarts = guard.restarts,
        guardLiveUpdates = guard.liveUpdates,
        featuresJson = features.statusJson(),
        qleaPriority = settings.qlea.priority.key,
        qleaQuality = settings.qlea.quality.key,
        qleaEffectiveQuality = settings.qlea.effectiveQuality().key,
        qleaLatency = settings.qlea.latency.key,
        statusNotification = settings.statusNotification,
        autoLossless = settings.autoLossless,
        codecSwitchJson = switcher.toJson(now),
        transportSwitchJson = transportSwitch?.toJson(),
        recovering = now < recoveringUntilMs,
    )

    private fun writeStatus(snap: StatusSnapshot) = synchronized(statusLock) {
        val json = JSONObject()
            .put("schema", 1)
            .put("profile", profile.id)
            .put("aptx_ll_supported", profile.aptxLlSupported)
            .put("aptx_ll_max_rate_hz", profile.aptxLlMaxRateHz ?: JSONObject.NULL)
            .put("device", snap.codec?.let {
                JSONObject().put("address", it.address).put("name", it.name ?: JSONObject.NULL)
                    .put("codec_type", it.type).put("sample_rate_hz", it.sampleRateHz)
                    .put("bits_per_sample", it.bitsPerSample).put("codec_specific1", it.specific1)
                    .put("choices", JSONArray(it.choices.map { c ->
                        JSONObject().put("family", c.family).put("sample_rates_hz", JSONArray(c.rates))
                            .put("bits_per_sample", JSONArray(c.bits))
                    }))
            } ?: JSONObject.NULL)
            .put("quality_lock", JSONObject()
                .put("mode", snap.decision.mode?.key ?: JSONObject.NULL)
                .put("level", snap.decision.level)
                .put("rate_code", snap.decision.rateCode)
                .put("graph", snap.guardCheck)
                .put("restarts", snap.guardRestarts)
                .put("live_updates", snap.guardLiveUpdates))
            .put("hal_pid", snap.halPid ?: JSONObject.NULL)
            .put("hal_hook", snap.hook?.toJson()?.apply { remove("last_change_ns"); remove("sequence") } ?: JSONObject.NULL)
            .put("features", snap.featuresJson)
            .put("qlea", JSONObject()
                .put("priority", snap.qleaPriority)
                .put("quality", snap.qleaQuality)
                .put("effective_quality", snap.qleaEffectiveQuality)
                .put("latency", snap.qleaLatency)
                .put("le_device", snap.leDevice?.let { (addr, name) ->
                    JSONObject().put("address", addr).put("name", name ?: JSONObject.NULL)
                } ?: JSONObject.NULL))
            .put("link", link.statusJson() ?: JSONObject.NULL)
            .put("link_error", link.lastError ?: JSONObject.NULL)
            .put("status_notification", snap.statusNotification)
            .put("auto_lossless", snap.autoLossless)
            .put("codec_switch", snap.codecSwitchJson ?: JSONObject.NULL)
            .put("transport_switch", snap.transportSwitchJson ?: JSONObject.NULL)
            .put("recovering", snap.recovering)
        val text = json.toString()
        if (text == lastStatus) return@synchronized
        lastStatus = text
        json.put("updated_ms", System.currentTimeMillis())
        RootFiles.writeAtomic(STATUS_FILE, json.toString() + "\n", 0b110_000_000, sync = false)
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

    /** Installs the module's bundled app when the installed package/marker is stale. */
    private fun ensureModuleApkInstalled(moduleDir: File) {
        val apk = File(moduleDir, "shizuka.apk")
        if (!apk.isFile) {
            log("app auto-update: ${apk.path} is missing")
            return
        }
        val sha = runCatching { Sys.sha256(apk) }.getOrNull() ?: run {
            log("app auto-update: failed to hash ${apk.path}")
            return
        }
        val marker = File(Paths.STATE_DIR, "app.sha256")
        fun packagePresent(): Boolean = runCatching {
            val out = Sys.run("pm", "path", "dev.shizuka.galaxy", timeoutS = 10)
            out.code == 0 && out.text.contains("package:")
        }.getOrDefault(false)
        val marked = runCatching { marker.readText().trim() }.getOrDefault("")
        if (marked == sha && packagePresent()) return
        log("app auto-update: installing dev.shizuka.galaxy ($sha)")
        val quoted = apk.path.replace("'", "'\\''")
        val cmd = "cat '$quoted' | pm install -r -d -g -S ${apk.length()} 2>&1"
        var last = ""
        for (attempt in 1..2) {
            val out = runCatching {
                Sys.runProcess(ProcessBuilder("sh", "-c", cmd), timeoutMs = 90_000, timeoutText = "pm install timeout")
            }.getOrElse { Sys.Out(-1, it.message ?: it.toString()) }
            last = out.text
            if (out.code == 0 && out.text.contains("Success")) {
                runCatching { RootFiles.writeAtomic(marker, "$sha\n", 0b110_000_000) }
                log("app auto-update: installed $sha")
                return
            }
            log("app auto-update attempt $attempt failed (code=${out.code}): ${out.text.take(500)}")
            if (attempt < 2) Thread.sleep(2_000)
        }
        log("app auto-update: giving up: ${last.take(500)}")
    }
}
