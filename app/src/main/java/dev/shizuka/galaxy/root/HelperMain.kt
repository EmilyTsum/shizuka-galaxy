// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.os.Handler
import android.os.Looper
import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.core.QualityLockSettings
import dev.shizuka.galaxy.core.RootFiles
import java.io.File
import org.json.JSONObject

/**
 * Resident root helper, started by the module's service.sh through app_process.
 *
 * Every second: read the active A2DP device's codec, pick its quality-lock
 * level from the settings (design #8, #9), write the HAL control file when it
 * changes, and record the hook's SHZQL01 state (design #20) in status.json.
 *
 * Not yet: applying features (on-device patching, mounts, trial; #5-#7, #18)
 * and re-selecting the codec after a rate mismatch (#21).
 */
object HelperMain {
    private const val TICK_MS = 1000L
    private const val RECONNECT_MS = 5000L
    val STATUS_FILE = File(Paths.STATE_DIR, "status.json")

    private lateinit var handler: Handler
    private lateinit var profile: DeviceProfile
    private lateinit var controller: QualityLockController
    private var bridge: BluetoothBridge? = null
    private var settings = QualityLockSettings(emptyMap())
    private var settingsStamp = -1L
    private var lastStatus: String? = null
    private var hookPid = -1
    private var hookAddress: Long? = null

    @JvmStatic
    fun main(args: Array<String>) {
        val moduleDir = File(args.firstOrNull() ?: Paths.MODULE_DIR)
        log("shizuka-helper ${BuildConfig.VERSION_NAME} started (module=$moduleDir)")
        Looper.prepareMainLooper()
        handler = Handler(Looper.getMainLooper())
        profile = DeviceProfile.detect(moduleDir) ?: run {
            log("no device profile matches this device; quality lock stays off")
            Looper.loop()
            return
        }
        log("device profile ${profile.id}")
        controller = QualityLockController(profile)
        handler.post(::tick)
        Looper.loop()
    }

    private fun tick() {
        try {
            val b = bridge ?: runCatching { BluetoothBridge.connect() }
                .onFailure { log("bluetooth not ready: ${it.message}") }
                .getOrNull()?.also { bridge = it }
            if (b == null) {
                handler.postDelayed(::tick, RECONNECT_MS)
                return
            }
            b.ensureProxy()
            val codec = runCatching { b.activeCodec() }.getOrElse { log("codec read failed: ${it.message}"); null }
            reloadSettings()
            val decision = controller.decide(codec, settings)
            if (controller.apply(decision)) log("control ${decision.line} (${decision.mode?.key ?: "none"}, ${codec?.address ?: "no device"})")
            writeStatus(codec, decision)
        } catch (t: Throwable) {
            log("tick failed: $t")
        }
        handler.postDelayed(::tick, TICK_MS)
    }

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

    private fun writeStatus(codec: ActiveCodec?, decision: QualityLockController.Decision) {
        val halPid = RootFiles.systemProperty("init.svc_debug_pid.${profile.audioHalService}").toIntOrNull()
        val hal = halPid?.let { pid -> readHook(pid) }
        val json = JSONObject()
            .put("schema", 1)
            .put("profile", profile.id)
            .put("device", codec?.let {
                JSONObject().put("address", it.address).put("name", it.name ?: JSONObject.NULL)
                    .put("codec_type", it.type).put("sample_rate_hz", it.sampleRateHz)
                    .put("bits_per_sample", it.bitsPerSample).put("codec_specific1", it.specific1)
            } ?: JSONObject.NULL)
            .put("quality_lock", JSONObject()
                .put("mode", decision.mode?.key ?: JSONObject.NULL)
                .put("level", decision.level)
                .put("rate_code", decision.rateCode))
            .put("hal_pid", halPid ?: JSONObject.NULL)
            .put("hal_hook", hal?.toJson()?.apply { remove("last_change_ns"); remove("sequence") } ?: JSONObject.NULL)
        val text = json.toString()
        if (text == lastStatus) return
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
