// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.cli

import android.os.Handler
import android.os.Looper
import android.system.Os
import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.LockMode
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.Requests
import dev.shizuka.galaxy.core.ModuleStatus
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.core.QualityLockSettings
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.root.BluetoothBridge
import dev.shizuka.galaxy.root.ControllerRssi
import dev.shizuka.galaxy.root.HelperMain
import dev.shizuka.galaxy.root.LinkObserver
import dev.shizuka.galaxy.root.StreamRestart
import dev.shizuka.galaxy.patch.GslPatcher
import dev.shizuka.galaxy.patch.GslProfiles
import dev.shizuka.galaxy.patch.PatchException
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlin.system.exitProcess

/**
 * Entry point of `/system/bin/shizuka`, run as root through app_process.
 * The app calls the same commands with `--json`.
 */
object CliMain {
    private const val USAGE = """usage: shizuka [--json] <command>

commands:
  status [--observe] [--watch]
             module, helper and codec state; --observe asks the helper to
             read the encoder's link state (bitrate, level, RSSI) for a while;
             --watch (with --json) streams status updates as JSON lines
  codec      show the codec and what the earbuds offer
  codec adaptive hq|ll <rate> <bits> | codec lossless hq 44100 16
             ask Android to use that codec and format for the active device
  lock       show quality lock settings
  lock <address|active> <hq96|hq48|lossless> <0-5>
             set the lock level for one earbud and mode (0 = off)
  notify [on|off]
             show or toggle the silent playback status notification
  feature    list features and their state
  feature <name> on|off
             apply (first time: as a trial) or remove a feature; restarts audio
  qlea       show QLEA (aptX Adaptive LE) settings and LE Audio device
  qlea priority <48k|96k|lc3_ll|lc3>
             set LE Audio Media codec priority (restarts Bluetooth when QLEA is on)
  qlea quality <auto6|auto5|lock5|lock4|lock3>
             LE quality: adapt up to QHS 6 or 5, or lock at QHS 5, 4 or 3
             (no Bluetooth restart; a playing LE stream reopens to apply it)
  qlea transport <le|a2dp> [address]
             switch Dual Mode earbuds between LE Audio and A2DP connection policy
  apply      apply the features that are on but not applied since the phone
             started, together (one Bluetooth/audio restart)
  trial      show running trials
  trial confirm|rollback [name]
             keep a trial feature, or undo it now
  version    print the version

developer:
  dev patch-gsl <stock.so> <payload.elf> <profile.json> <out.so>
             build a quality-lock libar-gsl.so (does not install it)
  dev qlock-state <pid>
             read the quality lock record from the audio HAL process
  dev a2dp-restart [hold-ms] | dev le-restart [hold-ms]
             suspend and resume the A2DP or LE Audio stream so it reopens
  dev refresh-codecs
             ask Android to refresh the active device's selectable codecs
  dev rssi <address>
             read the controller's RSSI for a connected device"""

    @JvmStatic
    fun main(args: Array<String>) {
        val json = "--json" in args
        val rest = args.filter { it != "--json" }
        val code = when (rest.firstOrNull()) {
            "status" -> status(json, "--observe" in rest, "--watch" in rest)
            "version" -> { println(BuildConfig.VERSION_NAME); 0 }
            "dev" -> dev(rest.drop(1))
            "lock" -> lock(rest.drop(1), json)
            "notify" -> notifySetting(rest.drop(1), json)
            "feature" -> feature(rest.drop(1), json)
            "qlea" -> qlea(rest.drop(1), json)
            "trial" -> trial(rest.drop(1), json)
            "apply" -> request(JSONObject().put("op", "apply"), json)
            "codec" -> codec(rest.drop(1), json)
            null, "-h", "--help", "help" -> { println(USAGE); 0 }
            else -> { System.err.println("shizuka: unknown command '${rest[0]}'\n\n$USAGE"); 64 }
        }
        exitProcess(code)
    }

    private fun helperStatus(): JSONObject? =
        HelperMain.STATUS_FILE.takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

    private fun status(json: Boolean, observe: Boolean, watch: Boolean = false): Int {
        if (watch && json) return watchStatus(observe)
        if (observe) runCatching { RootFiles.writeAtomic(LinkObserver.REQUEST, "", 0b110_000_000) }
        val s = ModuleStatus.read()
        val h = helperStatus()
        if (json) {
            println(s.toJson().put("helper_status", h ?: JSONObject.NULL).toString())
            return 0
        }
        val module = when {
            s.moduleVersion == null -> "not installed"
            s.moduleEnabled -> s.moduleVersion
            else -> "${s.moduleVersion} (disabled)"
        }
        println("module   : $module")
        println("helper   : ${if (s.helperRunning) "running" else "stopped"}")
        if (s.oldModulePresent) println("warning  : old module s25_aptx_adaptive is still installed")
        if (h == null) return 0
        val dev = h.optJSONObject("device")
        val qleaObj = h.optJSONObject("qlea")
        val leDev = qleaObj?.optJSONObject("le_device")
        println("device   : " + when {
            dev != null -> "${dev.optString("name")} ${dev.getString("address")}  type ${dev.getInt("codec_type")}, " +
                "${dev.getInt("sample_rate_hz")} Hz / ${dev.getInt("bits_per_sample")} bit"
            leDev != null -> "${leDev.optString("name")} ${leDev.optString("address")}  LE Audio"
            else -> "no active Bluetooth audio device"
        })
        if (qleaObj != null) {
            println("qlea     : priority ${qleaObj.optString("priority")}, quality ${qleaObj.optString("quality")}")
        }
        // The Classic quality lock; over LE Audio the qlea line above says what holds.
        if (dev != null) {
            val q = h.getJSONObject("quality_lock")
            val mode = q.opt("mode").takeIf { it is String } ?: "not lockable"
            val live = q.optInt("live_updates")
            println("lock     : $mode, level ${q.getInt("level")}" + (if (q.getInt("level") == 0) " (off)" else "") +
                ", graph ${q.optString("graph", "none")}, restarts ${q.optInt("restarts")}" +
                if (live > 0) ", live $live" else "")
        }
        if (dev != null) {
            val hook = h.optJSONObject("hal_hook")
            println("hal hook : " + if (hook == null) "not loaded" else
                "last ${hook.getString("last_result")}, applied ${hook.getLong("applied")}, " +
                    "rate mismatch ${hook.getLong("rate_mismatch")}, failed ${hook.getLong("failed")}")
        }
        h.optJSONObject("link")?.let { l ->
            fun v(k: String) = l.opt(k).takeIf { it != null && it != JSONObject.NULL }
            // While the Classic lock holds, the encoder reports no level: it is the locked one.
            val q = h.optJSONObject("quality_lock")
            val locked = dev != null && q != null && q.optInt("level") > 0 && q.optString("graph") == "ok"
            val level = v("level")?.let { "$it" + (v("level_source")?.let { s -> " ($s)" } ?: "") }
                ?: if (locked) "${q!!.optInt("level")} (locked)" else "?"
            val mode = when (v("lossless")) {
                true -> ", Lossless"
                false -> ", Lossy"
                else -> ""
            }
            val prof = l.optJSONObject("qlea")?.optString("profile")?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""
            println("link     : " + if (!l.optBoolean("active")) "not streaming" else
                "bitrate ${v("bitrate_bps")?.let { "${(it as Number).toLong() / 1000} kbps" } ?: "?"}" +
                    (v("target_bps")?.let { ", target ${(it as Number).toLong() / 1000} kbps" } ?: "") +
                    ", level $level$mode$prof" +
                    ", RSSI ${v("rssi_dbm")?.let { "$it dBm" } ?: "n/a"}")
        }
        h.optJSONObject("features")?.let { printFeatures(it) }
        return 0
    }

    /** Streams status JSON lines whenever status.json is replaced, keeping one root process alive. */
    private fun watchStatus(observe: Boolean): Int {
        var lastTouch = 0L
        var lastModuleCheck = 0L
        var lastIno = -1L
        var lastLine: String? = null
        var mod = ModuleStatus.read()
        val path = HelperMain.STATUS_FILE.path
        while (true) {
            val now = System.currentTimeMillis()
            if (observe && now - lastTouch >= 2_000L) {
                runCatching { RootFiles.writeAtomic(LinkObserver.REQUEST, "", 0b110_000_000) }
                lastTouch = now
            }
            val moduleTick = now - lastModuleCheck >= 2_000L
            if (moduleTick) {
                mod = ModuleStatus.read()
                lastModuleCheck = now
            }
            // writeAtomic renames a fresh temp file on every write, so st_ino changes every frame
            // without suffering from File.lastModified()'s 1-second resolution.
            val ino = runCatching { Os.stat(path).st_ino }.getOrDefault(0L)
            if (ino != lastIno || moduleTick || lastLine == null) {
                lastIno = ino
                val line = mod.toJson().put("helper_status", helperStatus() ?: JSONObject.NULL).toString()
                if (line != lastLine) {
                    lastLine = line
                    println(line)
                    System.out.flush()
                    if (System.out.checkError()) return 0
                }
            }
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                return 0
            }
        }
    }

    private fun printFeatures(f: JSONObject) {
        for (name in f.keys()) {
            val x = f.getJSONObject(name)
            val phase = x.getString("phase")
            val state = when {
                phase == "trial" -> "trial, ${x.optLong("trial_remaining_s")} s left (shizuka trial confirm)"
                phase == "on" && x.optBoolean("pending_apply") -> "on, not applied since the phone started (shizuka apply)"
                phase == "on" -> "on"
                !x.optBoolean("available") -> "unavailable: ${x.optString("unsupported_reason")}"
                else -> "off"
            }
            println("feature  : $name  $state")
            // Why it went off (failed, crashed); not for a feature this phone cannot use anyway.
            if (!x.isNull("note") && phase == "off" && x.optBoolean("available")) println("           ${x.getString("note")}")
        }
    }

    /** Sends a request to the helper, which owns mounts and restarts. */
    private fun request(body: JSONObject, json: Boolean): Int {
        if (!ModuleStatus.read().helperRunning) {
            System.err.println("shizuka: the helper is not running")
            return 1
        }
        // Patching Bluetooth.apk and restarting Bluetooth can take a minute or two.
        val answer = Requests.call(body, timeoutMs = 300_000) ?: run {
            System.err.println("shizuka: no answer from the helper")
            return 1
        }
        if (json) println(answer.toString()) else println(answer.optString("message"))
        return if (answer.optBoolean("ok")) 0 else 1
    }

    private fun feature(args: List<String>, json: Boolean): Int {
        if (args.isEmpty()) {
            val f = helperStatus()?.optJSONObject("features") ?: run {
                System.err.println("shizuka: no feature state yet (is the helper running?)")
                return 1
            }
            if (json) println(f.toString()) else printFeatures(f)
            return 0
        }
        val id = FeatureId.parse(args[0]) ?: run {
            System.err.println("shizuka: unknown feature '${args[0]}' (${FeatureId.entries.joinToString { it.key }})")
            return 64
        }
        val trialAt = args.indexOf("--trial-seconds")
        val trialSeconds = if (trialAt >= 0) args.getOrNull(trialAt + 1)?.toIntOrNull() ?: return 64 else null
        val op = when (args.getOrNull(1)) {
            "on" -> "enable"
            "off" -> "disable"
            else -> { System.err.println("usage: shizuka feature <name> on|off"); return 64 }
        }
        val body = JSONObject().put("op", op).put("feature", id.key)
        trialSeconds?.let { body.put("trial_seconds", it) }
        return request(body, json)
    }

    private fun trial(args: List<String>, json: Boolean): Int {
        val features = helperStatus()?.optJSONObject("features") ?: JSONObject()
        val inTrial = features.keys().asSequence().filter { features.getJSONObject(it).optString("phase") == "trial" }.toList()
        if (args.isEmpty()) {
            if (json) println(JSONObject().put("trials", JSONArray(inTrial)).toString())
            else if (inTrial.isEmpty()) println("no trial running")
            else inTrial.forEach { println("$it: ${features.getJSONObject(it).optLong("trial_remaining_s")} s left") }
            return 0
        }
        val op = when (args[0]) {
            "confirm" -> "confirm"
            "rollback" -> "rollback"
            else -> { System.err.println("usage: shizuka trial confirm|rollback [name]"); return 64 }
        }
        val name = args.getOrNull(1) ?: inTrial.singleOrNull() ?: run {
            System.err.println(if (inTrial.isEmpty()) "shizuka: no trial running" else "shizuka: name one of ${inTrial.joinToString()}")
            return 1
        }
        return request(JSONObject().put("op", op).put("feature", name), json)
    }

    private fun codec(args: List<String>, json: Boolean): Int {
        if (args.isEmpty()) {
            val dev = helperStatus()?.optJSONObject("device") ?: run {
                System.err.println("shizuka: no active A2DP device known to the helper")
                return 1
            }
            if (json) { println(dev.toString()); return 0 }
            println("${dev.optString("name")} ${dev.optString("address")}: type ${dev.optInt("codec_type")}, " +
                "${dev.optInt("sample_rate_hz")} Hz / ${dev.optInt("bits_per_sample")} bit, specific1 ${dev.optLong("codec_specific1")}")
            val choices = dev.optJSONArray("choices") ?: JSONArray()
            for (i in 0 until choices.length()) {
                val c = choices.getJSONObject(i)
                println("  ${c.optString("family")}: ${c.optJSONArray("sample_rates_hz")} Hz, ${c.optJSONArray("bits_per_sample")} bit")
            }
            return 0
        }
        val usage = "usage: shizuka codec adaptive hq|ll <rate> <bits> | shizuka codec lossless hq 44100 16"
        if (args.size != 4) { System.err.println(usage); return 64 }
        val (family, mode) = args[0] to args[1]
        val rate = args[2].toIntOrNull()
        val bits = args[3].toIntOrNull()
        val valid = when (family) {
            "adaptive" -> mode == "hq" || mode == "ll"
            "lossless" -> mode == "hq"
            else -> false
        }
        if (!valid || rate == null || bits == null) { System.err.println(usage); return 64 }
        return request(JSONObject().put("op", "codec").put("family", family).put("mode", mode)
            .put("sample_rate_hz", rate).put("bits_per_sample", bits), json)
    }

    private fun qlea(args: List<String>, json: Boolean): Int {
        val usage = "usage: shizuka qlea [priority <${QleaPriority.entries.joinToString("|") { it.key }}> | quality <${QleaQuality.entries.joinToString("|") { it.key }}> | transport <le|a2dp> [address]]"
        fun bad(): Int { System.err.println(usage); return 64 }
        if (args.isEmpty()) {
            val s = QualityLockSettings.load().qlea
            val leDev = helperStatus()?.optJSONObject("qlea")?.optJSONObject("le_device")
            if (json) {
                println(s.toJson().put("le_device", leDev ?: JSONObject.NULL).toString())
            } else {
                println("priority : ${s.priority.key}")
                println("quality  : ${s.quality.key} (" + listOfNotNull(
                    s.quality.minQhs?.let { "min_qhs=$it" }, "max_qhs=${s.quality.maxQhs}", s.quality.startQhs?.let { "force_qhs=$it" },
                ).joinToString(", ") + ")")
                println("le device: " + (leDev?.let { "${it.optString("name")} ${it.optString("address")}" } ?: "none"))
            }
            return 0
        }
        return when (args[0]) {
            "priority" -> if (args.size == 2 && QleaPriority.parse(args[1]) != null)
                request(JSONObject().put("op", "qlea_config").put("priority", args[1]), json) else bad()
            // "qhs": the name before 2026-12-03.
            "quality", "qhs" -> if (args.size == 2 && QleaQuality.parse(args[1]) != null)
                request(JSONObject().put("op", "qlea_config").put("quality", args[1]), json) else bad()
            "transport" -> if (args.size in 2..3 && args[1].lowercase() in setOf("le", "a2dp")) {
                val req = JSONObject().put("op", "transport_policy").put("mode", args[1].lowercase())
                if (args.size == 3) req.put("address", args[2])
                request(req, json)
            } else bad()
            else -> bad()
        }
    }

    private fun notifySetting(args: List<String>, json: Boolean): Int {
        val current = QualityLockSettings.load()
        val updated = when {
            args.isEmpty() -> current
            args.size == 1 && args[0].lowercase() in setOf("on", "off") -> {
                val next = current.withStatusNotification(args[0].lowercase() == "on")
                QualityLockSettings.save(next)
                next
            }
            else -> { System.err.println("usage: shizuka notify [on|off]"); return 64 }
        }
        if (json) println(JSONObject().put("status_notification", updated.statusNotification).toString())
        else println("status notification: ${if (updated.statusNotification) "on" else "off"}")
        return 0
    }

    private fun lock(args: List<String>, json: Boolean): Int {
        val settings = QualityLockSettings.load()
        if (args.isEmpty()) {
            if (json) println(settings.toJson().toString())
            else if (settings.levels.isEmpty()) println("no quality lock set")
            else settings.levels.toSortedMap().forEach { (addr, modes) ->
                println("$addr  " + LockMode.entries.joinToString("  ") { "${it.key}=${modes[it] ?: 0}" })
            }
            return 0
        }
        if (args.size != 3) {
            System.err.println("usage: shizuka lock <address|active> <hq96|hq48|lossless> <0-5>")
            return 64
        }
        val address = if (args[0] == "active") {
            helperStatus()?.optJSONObject("device")?.optString("address")?.takeIf { it.isNotEmpty() } ?: run {
                System.err.println("shizuka: no active A2DP device known to the helper")
                return 1
            }
        } else args[0]
        if (!Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}").matches(address)) {
            System.err.println("shizuka: not a Bluetooth address: $address")
            return 64
        }
        val mode = LockMode.parse(args[1]) ?: run {
            System.err.println("shizuka: mode must be hq96, hq48 or lossless")
            return 64
        }
        val level = args[2].toIntOrNull()?.takeIf { it in 0..5 } ?: run {
            System.err.println("shizuka: level must be 0..5")
            return 64
        }
        QualityLockSettings.save(settings.with(address, mode, level))
        if (json) println(JSONObject().put("address", QualityLockSettings.normalize(address))
            .put("mode", mode.key).put("level", level).toString())
        else println("${QualityLockSettings.normalize(address)} ${mode.key} = $level")
        return 0
    }

    private fun dev(args: List<String>): Int {
        val usage = "usage: shizuka dev patch-gsl <stock.so> <payload.elf> <profile.json> <out.so> | qlock-state <pid> | " +
            "a2dp-restart [hold-ms] | le-restart [hold-ms] | refresh-codecs | rssi <address>"
        val cmd = args.firstOrNull()
        return when {
            cmd == "qlock-state" && args.size == 2 -> {
                val state = args[1].toIntOrNull()?.let { pid -> runCatching { QlockState.read(pid) }.getOrNull() }
                if (state == null) { System.err.println("shizuka: no quality lock record in process ${args[1]}"); 1 }
                else { println(state.toJson().toString()); 0 }
            }
            (cmd == "a2dp-restart" || cmd == "le-restart") && args.size <= 2 -> {
                val key = if (cmd == "le-restart") StreamRestart.LE_AUDIO else StreamRestart.A2DP
                val (s, r) = StreamRestart.restart(args.getOrNull(1)?.toLongOrNull() ?: 300, key)
                println("suspend $s resume $r phone_state ${StreamRestart.phoneState()}")
                if (s == 0 && r == 0) 0 else 1
            }
            cmd == "refresh-codecs" && args.size == 1 -> refreshCodecs()
            cmd == "rssi" && args.size == 2 -> {
                Looper.prepareMainLooper()
                val bridge = BluetoothBridge.connect()
                val reader = ControllerRssi { bridge.adapter }
                try {
                    val rssi = reader.read(args[1])
                    println(if (rssi != null) "$rssi dBm" else "unavailable")
                    if (rssi != null) 0 else 1
                } finally {
                    reader.close()
                }
            }
            cmd == "patch-gsl" && args.size == 5 -> patchGsl(args.drop(1))
            cmd == "hci" && args.size == 3 -> {
                val ocf = args[1].removePrefix("0x").removePrefix("0X").toIntOrNull(16)
                if (ocf == null) { System.err.println("shizuka: invalid hex ocf '${args[1]}'"); 64 }
                else request(JSONObject().put("op", "hci_vendor").put("ocf", ocf).put("hex", args[2]), false)
            }
            else -> { System.err.println(usage); 64 }
        }
    }

    /** Waits up to about 3 s for the A2DP proxy, then asks for a codec refresh. */
    private fun refreshCodecs(): Int {
        Looper.prepareMainLooper()
        val bridge = BluetoothBridge.connect()
        val handler = Handler(Looper.getMainLooper())
        var code = 1
        fun step(tries: Int) {
            when {
                bridge.ensureProxy() -> {
                    println("refreshSelectableCodecs -> ${bridge.refreshSelectableCodecs()}")
                    code = 0
                    bridge.close()
                    Looper.getMainLooper().quit()
                }
                tries > 20 -> { println("A2DP proxy timeout"); Looper.getMainLooper().quit() }
                else -> handler.postDelayed({ step(tries + 1) }, 150)
            }
        }
        handler.post { step(0) }
        Looper.loop()
        return code
    }

    private fun patchGsl(paths: List<String>): Int {
        val (stockPath, payloadPath, profilePath, outPath) = paths
        return try {
            val stock = File(stockPath).readBytes()
            val profile = GslProfiles.parse(File(profilePath).readText(), GslPatcher.sha256(stock))
            val result = GslPatcher.patch(stock, File(payloadPath).readBytes(), profile)
            File(outPath).writeBytes(result.bytes)
            val r = result.report
            println(JSONObject()
                .put("stock_sha256", r.stockSha256)
                .put("payload_sha256", r.payloadSha256)
                .put("patched_sha256", r.patchedSha256)
                .put("state_rva", "0x" + r.stateRva.toString(16))
                .put("profile_rva", "0x" + r.profileRva.toString(16))
                .put("edits", JSONArray(r.edits.map {
                    JSONObject().put("name", it.name).put("rva", "0x" + it.rva.toString(16))
                        .put("target", "0x" + it.target.toString(16))
                }))
                .toString(2))
            0
        } catch (e: PatchException) {
            System.err.println("shizuka: patch-gsl: ${e.message}")
            3
        }
    }
}
