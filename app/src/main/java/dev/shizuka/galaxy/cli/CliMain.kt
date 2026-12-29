// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.cli

import android.os.Handler
import android.os.Looper
import android.system.Os
import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.LockMode
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.Requests
import dev.shizuka.galaxy.core.ModuleStatus
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.core.QualityLockSettings
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.core.optStringOrNull
import dev.shizuka.galaxy.root.BluetoothBridge
import dev.shizuka.galaxy.root.ControllerRssi
import dev.shizuka.galaxy.root.HelperMain
import dev.shizuka.galaxy.root.LinkObserver
import dev.shizuka.galaxy.root.StreamRestart
import dev.shizuka.galaxy.root.Sys
import dev.shizuka.galaxy.patch.ApkRewriter
import dev.shizuka.galaxy.patch.AppendPatcher
import dev.shizuka.galaxy.patch.AptxPort
import dev.shizuka.galaxy.patch.AptxProfile
import dev.shizuka.galaxy.patch.BtaoQleaPatcher
import dev.shizuka.galaxy.patch.DexPatcher
import dev.shizuka.galaxy.patch.GslAnalyzer
import dev.shizuka.galaxy.patch.GslPatcher
import dev.shizuka.galaxy.patch.GslProfiles
import dev.shizuka.galaxy.patch.PatchException
import dev.shizuka.galaxy.patch.QualcommNvm
import dev.shizuka.galaxy.patch.QleaJniPatcher
import dev.shizuka.galaxy.patch.QleaProfile
import dev.shizuka.galaxy.patch.SemanticDexPatcher
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.system.exitProcess

/**
 * Entry point of `/system/bin/shizuka`, run as root through app_process.
 * The app calls the same commands with `--json`.
 */
object CliMain {
    private val MAC_REGEX = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
    private const val MAX_RESTART_HOLD_MS = 5_000L

    private const val USAGE = """usage: shizuka [--json] <command>

commands:
  status [--observe] [--watch]
             module, helper and codec state; --observe asks the helper to
             read the encoder's link state (bitrate, level, RSSI) for a while;
             --watch (with --json) streams status updates as JSON lines
  codec      show the codec and what the earbuds offer
  codec adaptive hq|ll <rate> <bits> | codec lossless hq 44100 16
             ask Android to use that codec and format for the active device
  codec auto on|off
             switch a connected earbud that offers aptX Lossless to it automatically
  lock       show quality lock settings
  lock <address|active> <hq96|hq48|lossless> <0-5>
             set the lock level for one earbud and mode (0 = off)
  notify [on|off]
             show or toggle the silent playback status notification
  feature    list features and their state
  feature <name> on|off [--trial-seconds <60-900>]
             apply (first time: as a trial) or remove a feature; restarts audio
  feature refresh [name] [--force]
             rebuild and swap mounts for features whose patch recipe changed
  qlea       show QLEA (aptX Adaptive LE) settings and LE Audio device
  qlea priority <48k|96k|lc3_ll|lc3>
             set LE Audio Media codec priority (restarts Bluetooth when QLEA is on)
  qlea quality <auto6|auto56|auto5|lock6|lock5|lock4|lock3>
             LE quality: adapt up to QHS 6 or 5 (or 5–6 only), or lock at QHS 6, 5, 4 or 3
             (no Bluetooth restart; a playing LE stream reopens to apply it)
  qlea latency <normal|balanced|low|ultra>
             aptX LE transport latency via controller Tag 248 (normal ~104 ms / FT 7,
             balanced ~74 ms / FT 5, low ~29 ms / FT 2, ultra ~14 ms / FT 1; no BT restart)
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
             read the controller's RSSI for a connected device
  dev hci <ocf> <hex>
             send a vendor-specific HCI command (ocf in 0x0..0x3ff)
  dev probe  check dynamic patcher compatibility on this Galaxy device"""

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
        if (watch && !json) {
            System.err.println("shizuka: --watch requires --json")
            return 64
        }
        if (watch && json) return watchStatus(observe)
        if (observe) runCatching { RootFiles.writeAtomic(LinkObserver.REQUEST, "", 0b110_000_000) }
        val s = ModuleStatus.read()
        var h = helperStatus()
        if (observe && s.helperRunning && h != null && h.optJSONObject("link") == null &&
            (h.optJSONObject("device") != null || h.optJSONObject("qlea")?.optJSONObject("le_device") != null)
        ) {
            val deadline = System.nanoTime() + 2_500_000_000L
            while (System.nanoTime() < deadline) {
                runCatching { Thread.sleep(200L) }
                val fresh = helperStatus()
                if (fresh != null) {
                    h = fresh
                    if (fresh.optJSONObject("link") != null || fresh.optStringOrNull("link_error") != null) break
                }
            }
        }
        if (json) {
            println(s.toJson().put("helper_status", h ?: JSONObject.NULL).toString())
            return 0
        }
        val module = when {
            s.moduleVersion == null -> "not installed"
            s.moduleEnabled -> s.moduleVersion
            else -> "${s.moduleVersion} (disabled)"
        }
        println("module   : $module" + (s.moduleBuild?.let { " (build $it)" } ?: ""))
        println("helper   : ${if (s.helperRunning) "running" else "stopped"}")
        if (s.oldModulePresent) println("warning  : old module s25_aptx_adaptive is still installed")
        if (s.updatePending) {
            println("warning  : a flashed module (build ${s.pendingBuild ?: "unknown"}) replaces this one at the next reboot")
        }
        if (h == null) return 0
        val dev = h.optJSONObject("device")
        val qleaObj = h.optJSONObject("qlea")
        val leDev = qleaObj?.optJSONObject("le_device")
        println("device   : " + when {
            dev != null -> "${dev.optStringOrNull("name").orEmpty()} ${dev.optStringOrNull("address") ?: "?"}  type ${dev.optInt("codec_type", -1)}, " +
                "${dev.optInt("sample_rate_hz")} Hz / ${dev.optInt("bits_per_sample")} bit"
            leDev != null -> "${leDev.optStringOrNull("name").orEmpty()} ${leDev.optStringOrNull("address") ?: "?"}  LE Audio"
            else -> "no active Bluetooth audio device"
        })
        if (qleaObj != null) {
            val lat = qleaObj.optStringOrNull("latency") ?: "normal"
            val q = qleaObj.optStringOrNull("quality") ?: "?"
            val eff = qleaObj.optStringOrNull("effective_quality")
            val effNote = if (eff != null && eff != q) " (effective $eff)" else ""
            println("qlea     : priority ${qleaObj.optStringOrNull("priority") ?: "?"}, quality $q$effNote, latency $lat")
        }
        // The Classic quality lock; over LE Audio the qlea line above says what holds.
        if (dev != null) {
            h.optJSONObject("quality_lock")?.let { q ->
                val mode = q.optStringOrNull("mode") ?: "not lockable"
                val level = q.optInt("level")
                val live = q.optInt("live_updates")
                println("lock     : $mode, level $level" + (if (level == 0) " (off)" else "") +
                    ", graph ${q.optStringOrNull("graph") ?: "none"}, restarts ${q.optInt("restarts")}" +
                    if (live > 0) ", live $live" else "")
            }
        }
        if (dev != null) {
            val hook = h.optJSONObject("hal_hook")
            println("hal hook : " + if (hook == null) "not loaded" else
                "last ${hook.optStringOrNull("last_result") ?: "?"}, applied ${hook.optLong("applied")}, " +
                    "rate mismatch ${hook.optLong("rate_mismatch")}, failed ${hook.optLong("failed")}")
        }
        h.optJSONObject("link")?.let { l ->
            fun v(k: String) = l.opt(k).takeIf { it != null && it != JSONObject.NULL }
            // While the Classic lock holds, the encoder reports no level: it is the locked one.
            val q = h.optJSONObject("quality_lock")
            val locked = dev != null && q != null && q.optInt("level") > 0 && q.optStringOrNull("graph") == "ok"
            val level = v("level")?.let { "$it" + (v("level_source")?.let { s -> " ($s)" } ?: "") }
                ?: if (locked) "${q!!.optInt("level")} (locked)" else "?"
            val mode = when (v("lossless")) {
                true -> ", Lossless"
                false -> ", Lossy"
                else -> ""
            }
            val prof = l.optJSONObject("qlea")?.optStringOrNull("profile")?.let { " ($it)" } ?: ""
            println("link     : " + if (!l.optBoolean("active")) "not streaming" else
                "bitrate ${v("bitrate_bps")?.let { (it as? Number)?.let { n -> "${n.toLong() / 1000} kbps" } } ?: "?"}" +
                    (v("target_bps")?.let { (it as? Number)?.let { n -> ", target ${n.toLong() / 1000} kbps" } } ?: "") +
                    ", level $level$mode$prof" +
                    ", RSSI ${v("rssi_dbm")?.let { "$it dBm" } ?: "n/a"}")
        }
        h.optJSONObject("features")?.let { printFeatures(it) }
        return 0
    }

    /** Streams status JSON lines whenever status.json is replaced, keeping one root process alive. */
    private fun watchStatus(observe: Boolean): Int {
        val stopped = AtomicBoolean(false)
        val mainThread = Thread.currentThread()
        Thread({
            try {
                while (System.`in`.read() != -1) {
                    // Drain any input; exit as soon as the parent closes stdin.
                }
            } catch (_: Throwable) {
            } finally {
                stopped.set(true)
                mainThread.interrupt()
            }
        }, "watch-stdin-eof").apply {
            isDaemon = true
            start()
        }
        val intervalNs = 2_000_000_000L
        var lastTouchNs = System.nanoTime() - intervalNs
        var lastModuleCheckNs = System.nanoTime() - intervalNs
        var lastIno = -1L
        var lastLine: String? = null
        var parseErrors = 0
        var mod = ModuleStatus.read()
        val path = HelperMain.STATUS_FILE.path
        while (!stopped.get()) {
            val nowNs = System.nanoTime()
            if (observe && nowNs - lastTouchNs >= intervalNs) {
                runCatching { RootFiles.writeAtomic(LinkObserver.REQUEST, "", 0b110_000_000) }
                lastTouchNs = nowNs
            }
            val moduleTick = nowNs - lastModuleCheckNs >= intervalNs
            if (moduleTick) {
                mod = ModuleStatus.read()
                lastModuleCheckNs = nowNs
                if (System.out.checkError()) return 0
            }
            // writeAtomic renames a fresh temp file on every write, so st_ino changes every frame
            // without suffering from File.lastModified()'s 1-second resolution.
            val ino = runCatching { Os.stat(path).st_ino }.getOrDefault(0L)
            if (ino != lastIno || moduleTick || lastLine == null) {
                val parsedHelper = runCatching { JSONObject(HelperMain.STATUS_FILE.readText()).toString() }.getOrNull()
                if (parsedHelper == null && lastLine != null && HelperMain.STATUS_FILE.isFile && ++parseErrors < 10) {
                    // Transient read/parse race during atomic swap; retry on the next tick.
                } else {
                    parseErrors = 0
                    lastIno = ino
                    val rawHelper = parsedHelper ?: "null"
                    val modJson = mod.toJson().toString()
                    val line = modJson.dropLast(1) + ",\"helper_status\":" + rawHelper + "}"
                    if (line != lastLine) {
                        lastLine = line
                        println(line)
                        System.out.flush()
                        if (System.out.checkError()) return 0
                    }
                }
            }
            if (stopped.get()) break
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                return 0
            }
        }
        return 0
    }

    private fun printFeatures(f: JSONObject) {
        for (name in f.keys()) {
            val x = f.optJSONObject(name) ?: continue
            val phase = x.optStringOrNull("phase") ?: "unknown"
            val state = when {
                phase == "trial" -> "trial, ${x.optLong("trial_remaining_s")} s left (shizuka trial confirm)"
                phase == "on" && x.optBoolean("pending_apply") -> "on, not applied since the phone started (shizuka apply)"
                phase == "on" && x.optBoolean("stale") -> "on, update available (shizuka feature refresh)"
                phase == "on" -> "on"
                !x.optBoolean("available") -> "unavailable: ${x.optStringOrNull("unsupported_reason").orEmpty()}"
                else -> "off"
            }
            println("feature  : $name  $state")
            // Why it went off (failed, crashed); not for a feature this phone cannot use anyway.
            val note = x.optStringOrNull("note")
            if (note != null && phase == "off" && x.optBoolean("available")) println("           $note")
        }
    }

    /** Sends a request to the helper, which owns mounts and restarts. */
    private fun request(body: JSONObject, json: Boolean): Int {
        if (!ModuleStatus.read().helperRunning) {
            val msg = "the helper is not running"
            if (json) println(JSONObject().put("ok", false).put("message", msg).toString())
            System.err.println("shizuka: $msg")
            return 1
        }
        // Patching Bluetooth.apk and restarting Bluetooth can take a minute or two.
        val answer = Requests.call(body, timeoutMs = 300_000) ?: run {
            val msg = "no answer from the helper"
            if (json) println(JSONObject().put("ok", false).put("message", msg).toString())
            System.err.println("shizuka: $msg")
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
        if (args[0] == "refresh") {
            val rest = args.drop(1)
            val force = "--force" in rest
            val positional = rest.filter { it != "--force" }
            if (positional.size > 1 || positional.any { it.startsWith("-") }) {
                System.err.println("usage: shizuka feature refresh [name] [--force]")
                return 64
            }
            val body = JSONObject().put("op", "refresh").put("force", force)
            positional.singleOrNull()?.let { raw ->
                val id = FeatureId.parse(raw) ?: run {
                    System.err.println("shizuka: unknown feature '$raw' (${FeatureId.entries.joinToString { it.key }})")
                    return 64
                }
                body.put("feature", id.key)
            }
            return request(body, json)
        }
        val id = FeatureId.parse(args[0]) ?: run {
            System.err.println("shizuka: unknown feature '${args[0]}' (${FeatureId.entries.joinToString { it.key }})")
            return 64
        }
        val op = when (args.getOrNull(1)) {
            "on" -> "enable"
            "off" -> "disable"
            else -> { System.err.println("usage: shizuka feature <name> on|off [--trial-seconds <60-900>]"); return 64 }
        }
        val extra = args.drop(2)
        val trialSeconds = when {
            extra.isEmpty() -> null
            op == "enable" && extra.size == 2 && extra[0] == "--trial-seconds" -> {
                val parsed = extra[1].toIntOrNull()
                if (parsed == null || parsed !in 60..900) {
                    System.err.println("shizuka: --trial-seconds requires an integer in 60..900")
                    return 64
                }
                parsed
            }
            else -> {
                System.err.println("usage: shizuka feature <name> on|off [--trial-seconds <60-900>]")
                return 64
            }
        }
        val body = JSONObject().put("op", op).put("feature", id.key)
        trialSeconds?.let { body.put("trial_seconds", it) }
        return request(body, json)
    }

    private fun trial(args: List<String>, json: Boolean): Int {
        val features = helperStatus()?.optJSONObject("features") ?: JSONObject()
        val inTrial = features.keys().asSequence()
            .filter { features.optJSONObject(it)?.optStringOrNull("phase") == "trial" }
            .toList()
        if (args.isEmpty()) {
            if (json) println(JSONObject().put("trials", JSONArray(inTrial)).toString())
            else if (inTrial.isEmpty()) println("no trial running")
            else inTrial.forEach { println("$it: ${features.optJSONObject(it)?.optLong("trial_remaining_s") ?: 0} s left") }
            return 0
        }
        val op = when (args[0]) {
            "confirm" -> "confirm"
            "rollback" -> "rollback"
            else -> { System.err.println("usage: shizuka trial confirm|rollback [name]"); return 64 }
        }
        val name = if (args.size >= 2) {
            val id = FeatureId.parse(args[1]) ?: run {
                System.err.println("shizuka: unknown feature '${args[1]}' (${FeatureId.entries.joinToString { it.key }})")
                return 64
            }
            id.key
        } else {
            inTrial.singleOrNull() ?: run {
                System.err.println(if (inTrial.isEmpty()) "shizuka: no trial running" else "shizuka: name one of ${inTrial.joinToString()}")
                return 1
            }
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
            println("${dev.optStringOrNull("name").orEmpty()} ${dev.optStringOrNull("address") ?: "?"}: type ${dev.optInt("codec_type", -1)}, " +
                "${dev.optInt("sample_rate_hz")} Hz / ${dev.optInt("bits_per_sample")} bit, specific1 ${dev.optLong("codec_specific1")}")
            val choices = dev.optJSONArray("choices") ?: JSONArray()
            for (i in 0 until choices.length()) {
                val c = choices.optJSONObject(i) ?: continue
                println("  ${c.optStringOrNull("family") ?: "?"}: ${c.optJSONArray("sample_rates_hz")} Hz, ${c.optJSONArray("bits_per_sample")} bit")
            }
            println("auto lossless: ${if (helperStatus()?.optBoolean("auto_lossless") == true) "on" else "off"}")
            return 0
        }
        if (args.size == 2 && args[0] == "auto" && (args[1] == "on" || args[1] == "off")) {
            return request(JSONObject().put("op", "codec_auto").put("enabled", args[1] == "on"), json)
        }
        val usage = "usage: shizuka codec adaptive hq|ll <rate> <bits> | shizuka codec lossless hq 44100 16 | shizuka codec auto on|off"
        if (args.size != 4) { System.err.println(usage); return 64 }
        val (family, mode) = args[0] to args[1]
        val rate = args[2].toIntOrNull()
        val bits = args[3].toIntOrNull()
        val valid = when (family) {
            "adaptive" -> mode == "hq" || mode == "ll"
            "lossless" -> mode == "hq"
            else -> false
        }
        if (!valid || rate == null || rate <= 0 || bits == null || bits <= 0) { System.err.println(usage); return 64 }
        return request(JSONObject().put("op", "codec").put("family", family).put("mode", mode)
            .put("sample_rate_hz", rate).put("bits_per_sample", bits), json)
    }

    private fun loadSettings(json: Boolean): QualityLockSettings? = try {
        QualityLockSettings.load()
    } catch (e: Exception) {
        val msg = "failed to load settings: ${e.message ?: e.javaClass.simpleName}"
        System.err.println("shizuka: $msg")
        if (json) println(JSONObject().put("ok", false).put("message", msg).toString())
        null
    }

    private inline fun <T> withSettingsLock(block: () -> T): T {
        File(Paths.STATE_DIR).mkdirs()
        return RandomAccessFile(File(Paths.STATE_DIR, "settings.lock"), "rw").use { raf ->
            raf.channel.lock().use { block() }
        }
    }

    private fun qlea(args: List<String>, json: Boolean): Int {
        val usage = "usage: shizuka qlea [priority <${QleaPriority.entries.joinToString("|") { it.key }}> | quality <${QleaQuality.entries.joinToString("|") { it.key }}> | latency <${dev.shizuka.galaxy.core.QleaLatency.entries.joinToString("|") { it.key }}> | transport <le|a2dp> [address] | restart]"
        fun bad(): Int { System.err.println(usage); return 64 }
        if (args.isEmpty()) {
            val s = loadSettings(json)?.qlea ?: return 1
            val leDev = helperStatus()?.optJSONObject("qlea")?.optJSONObject("le_device")
            if (json) {
                val eff = s.effectiveQuality()
                println(
                    s.toJson()
                        .put("effective_quality", eff.key)
                        .put("ft", s.latency.ft)
                        .put("nse", s.latency.nse)
                        .put("nominal_ms", s.latency.nominalMs)
                        .put("le_device", leDev ?: JSONObject.NULL)
                        .toString(),
                )
            } else {
                val eff = s.effectiveQuality()
                val effNote = if (eff != s.quality) " -> effective ${eff.key}" else ""
                println("priority : ${s.priority.key}")
                println("quality  : ${s.quality.key}$effNote (" + listOfNotNull(
                    eff.minQhs?.let { "min_qhs=$it" }, "max_qhs=${eff.maxQhs}", eff.startQhs?.let { "force_qhs=$it" },
                ).joinToString(", ") + ")")
                println("latency  : ${s.latency.key} (FT=${s.latency.ft}, NSE=${s.latency.nse}, ~${s.latency.nominalMs} ms)")
                println("le device: " + (leDev?.let { "${it.optStringOrNull("name").orEmpty()} ${it.optStringOrNull("address") ?: "?"}" } ?: "none"))
            }
            return 0
        }
        return when (args[0]) {
            "priority" -> {
                val p = if (args.size == 2) QleaPriority.parse(args[1]) else null
                if (p != null) request(JSONObject().put("op", "qlea_config").put("priority", p.key), json) else bad()
            }
            // Legacy alias for "quality".
            "quality", "qhs" -> {
                val q = if (args.size == 2) QleaQuality.parse(args[1]) else null
                if (q != null) request(JSONObject().put("op", "qlea_config").put("quality", q.key), json) else bad()
            }
            "latency" -> {
                val l = if (args.size == 2) dev.shizuka.galaxy.core.QleaLatency.parse(args[1]) else null
                if (l != null) request(JSONObject().put("op", "qlea_config").put("latency", l.key), json) else bad()
            }
            "transport" -> if (args.size in 2..3 && args[1].lowercase(Locale.ROOT) in setOf("le", "a2dp")) {
                val req = JSONObject().put("op", "transport_policy").put("mode", args[1].lowercase(Locale.ROOT))
                if (args.size == 3) {
                    if (!MAC_REGEX.matches(args[2])) {
                        System.err.println("shizuka: not a Bluetooth address: ${args[2]}")
                        return 64
                    }
                    req.put("address", args[2])
                }
                request(req, json)
            } else bad()
            "restart" -> if (args.size == 1) request(JSONObject().put("op", "qlea_restart"), json) else bad()
            else -> bad()
        }
    }

    private fun notifySetting(args: List<String>, json: Boolean): Int {
        if (args.isEmpty()) {
            val current = loadSettings(json) ?: return 1
            if (json) println(JSONObject().put("status_notification", current.statusNotification).toString())
            else println("status notification: ${if (current.statusNotification) "on" else "off"}")
            return 0
        }
        if (args.size != 1 || args[0].lowercase(Locale.ROOT) !in setOf("on", "off")) {
            System.err.println("usage: shizuka notify [on|off]")
            return 64
        }
        val enabled = args[0].lowercase(Locale.ROOT) == "on"
        if (ModuleStatus.read().helperRunning) {
            val answer = Requests.call(JSONObject().put("op", "notify").put("enabled", enabled), timeoutMs = 15_000)
            if (answer != null) {
                if (!answer.optBoolean("ok")) {
                    val msg = answer.optString("message", "failed to update notification setting")
                    if (json) println(answer.toString()) else System.err.println("shizuka: $msg")
                    return 1
                }
                if (json) println(JSONObject().put("status_notification", enabled).toString())
                else println("status notification: ${if (enabled) "on" else "off"}")
                return 0
            }
            if (ModuleStatus.read().helperRunning) {
                System.err.println("shizuka: no answer from the helper")
                return 1
            }
        }
        withSettingsLock {
            val latest = QualityLockSettings.load()
            QualityLockSettings.save(latest.withStatusNotification(enabled))
        }
        if (json) println(JSONObject().put("status_notification", enabled).toString())
        else println("status notification: ${if (enabled) "on" else "off"}")
        return 0
    }

    private fun lock(args: List<String>, json: Boolean): Int {
        if (args.isEmpty()) {
            val settings = loadSettings(json) ?: return 1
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
            helperStatus()?.optJSONObject("device")?.optStringOrNull("address") ?: run {
                System.err.println("shizuka: no active A2DP device known to the helper")
                return 1
            }
        } else args[0]
        if (!MAC_REGEX.matches(address)) {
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
        val norm = QualityLockSettings.normalize(address)
        if (ModuleStatus.read().helperRunning) {
            val answer = Requests.call(
                JSONObject().put("op", "lock").put("address", norm).put("mode", mode.key).put("level", level),
                timeoutMs = 15_000,
            )
            if (answer != null) {
                if (!answer.optBoolean("ok")) {
                    val msg = answer.optString("message", "failed to update quality lock")
                    if (json) println(answer.toString()) else System.err.println("shizuka: $msg")
                    return 1
                }
                if (json) println(JSONObject().put("address", norm).put("mode", mode.key).put("level", level).toString())
                else println("$norm ${mode.key} = $level")
                return 0
            }
            if (ModuleStatus.read().helperRunning) {
                System.err.println("shizuka: no answer from the helper")
                return 1
            }
        }
        withSettingsLock {
            val latest = QualityLockSettings.load()
            QualityLockSettings.save(latest.with(norm, mode, level))
        }
        if (json) println(JSONObject().put("address", norm)
            .put("mode", mode.key).put("level", level).toString())
        else println("$norm ${mode.key} = $level")
        return 0
    }

    private fun dev(args: List<String>): Int {
        val usage = "usage: shizuka dev patch-gsl <stock.so> <payload.elf> <profile.json> <out.so> | qlock-state <pid> | " +
            "a2dp-restart [hold-ms] | le-restart [hold-ms] | refresh-codecs | rssi <address> | hci <ocf> <hex> | probe"
        val cmd = args.firstOrNull()
        return when {
            cmd == "qlock-state" && args.size == 2 -> {
                val pid = args[1].toIntOrNull()?.takeIf { it > 0 } ?: run {
                    System.err.println("shizuka: invalid pid '${args[1]}'")
                    return 64
                }
                val state = runCatching { QlockState.read(pid) }.getOrNull()
                if (state == null) { System.err.println("shizuka: no quality lock record in process $pid"); 1 }
                else { println(state.toJson().toString()); 0 }
            }
            (cmd == "a2dp-restart" || cmd == "le-restart") && args.size <= 2 -> {
                val holdMs: Long? = if (args.size == 2) {
                    args[1].toLongOrNull()?.takeIf { it in 0L..MAX_RESTART_HOLD_MS } ?: run {
                        System.err.println("shizuka: hold-ms must be an integer in 0..$MAX_RESTART_HOLD_MS")
                        return 64
                    }
                } else null
                val phoneState = StreamRestart.phoneState()
                if (phoneState != 0) {
                    System.err.println("shizuka: refusing stream restart during call (phone_state $phoneState)")
                    return 1
                }
                val key = if (cmd == "le-restart") StreamRestart.LE_AUDIO else StreamRestart.A2DP
                val (s, r) = StreamRestart.restart(holdMs, key)
                println("suspend $s resume $r phone_state ${StreamRestart.phoneState()}")
                if (s == 0 && r == 0) 0 else 1
            }
            cmd == "refresh-codecs" && args.size == 1 -> refreshCodecs()
            cmd == "rssi" && args.size == 2 -> {
                if (!MAC_REGEX.matches(args[1])) {
                    System.err.println("shizuka: not a Bluetooth address: ${args[1]}")
                    return 64
                }
                Looper.prepareMainLooper()
                val bridge = BluetoothBridge.connect()
                val reader = ControllerRssi { bridge.adapter }
                try {
                    val rssi = reader.read(args[1])
                    println(if (rssi != null) "$rssi dBm" else "unavailable")
                    if (rssi != null) 0 else 1
                } finally {
                    reader.close()
                    bridge.close()
                }
            }
            cmd == "patch-gsl" && args.size == 5 -> patchGsl(args.drop(1))
            cmd == "hci" && args.size == 3 -> {
                val ocf = args[1].removePrefix("0x").removePrefix("0X").toIntOrNull(16)
                if (ocf == null || ocf !in 0..0x3ff) { System.err.println("shizuka: invalid hex ocf '${args[1]}' (expected 0x0..0x3ff)"); 64 }
                else request(JSONObject().put("op", "hci_vendor").put("ocf", ocf).put("hex", args[2]), false)
            }
            cmd == "probe" && args.size == 1 -> probeDevice()
            else -> { System.err.println(usage); 64 }
        }
    }

    /** Read-only compatibility probe for any Snapdragon Galaxy device. */
    private fun probeDevice(): Int {
        // Before the reboot that follows an install, the files are in modules_update.
        val moduleDir = File(Paths.MODULE_DIR).takeIf { File(it, "profiles").isDirectory } ?: File(Paths.MODULE_UPDATE_DIR)
        val mfr = RootFiles.systemProperty("ro.product.manufacturer")
        val model = RootFiles.systemProperty("ro.product.model")
        val hw = RootFiles.systemProperty("ro.hardware")
        val plat = RootFiles.systemProperty("ro.board.platform")
        val socMfr = RootFiles.systemProperty("ro.soc.manufacturer")
        val btSoc = RootFiles.systemProperty("persist.vendor.qcom.bluetooth.soc")
        val oneUi = RootFiles.systemProperty("ro.build.version.oneui")
        val btFw = RootFiles.systemProperty("vendor.bluetooth_fw_ver")
        val profile = DeviceProfile.detect(moduleDir)
        val socPart = if (socMfr.isNotEmpty()) ", soc=$socMfr" else ""
        println("device       : $mfr $model (hardware=$hw, platform=$plat$socPart, bt_soc=$btSoc)")
        if (oneUi.isNotEmpty() || btFw.isNotEmpty()) {
            val extra = listOfNotNull(
                oneUi.takeIf { it.isNotEmpty() }?.let { "oneui=$it" },
                btFw.takeIf { it.isNotEmpty() }?.let { "bt_fw=$it" },
            ).joinToString(", ")
            println("firmware     : $extra")
        }
        println("profile      : ${profile?.let { "${it.id} (audio_hal=${it.audioHalService})" } ?: "unsupported"}")
        val btHal = dev.shizuka.galaxy.root.BtAudioHal.detect()
        println("bt audio hal : ${btHal.summary()}")
        val mountEnv = dev.shizuka.galaxy.root.MountEnv.inspect()
        println("mount env    : ${mountEnv.probeSummary()}")

        // 1. libar-gsl.so (quality_lock)
        val gslFile = Sys.initView("/vendor/lib64/libar-gsl.so")
        println("quality_lock : " + when {
            !gslFile.isFile -> "missing /vendor/lib64/libar-gsl.so"
            Sys.mountedInInit("/vendor/lib64/libar-gsl.so") -> "mounted (already active)"
            else -> runCatching {
                val g = GslAnalyzer.analyze(gslFile.readBytes())
                "OK (dynamic: spfFill=0x${g.spfFillReturnRva.toString(16)}, reg=x${g.graphRegister}, portOff=0x${g.graphPortOffset.toString(16)}, sha=${g.stockSha256.take(12)})"
            }.getOrElse { "FAIL (${it.message})" }
        })

        // 2. Qualcomm NVM (qhs & controller_fw)
        val soc = dev.shizuka.galaxy.patch.QualcommBtSoc.parse(btSoc)
        val nvms = if (soc != null) {
            dev.shizuka.galaxy.patch.QualcommBtSoc.findNvms(soc, Sys.initView("/vendor/firmware"))
                .map { Sys.initView(it) }
        } else {
            Sys.initView("/vendor/firmware").listFiles()
                ?.filter { it.isFile && it.name.startsWith("hmtnv20.b") }
                ?.sortedBy { it.name }.orEmpty()
        }
        println("nvm (qhs/fw) : " + if (nvms.isEmpty()) "no ${soc?.nvmPrefix ?: "qualcomm"}* NVM found (bt_soc=$btSoc)" else {
            nvms.joinToString(", ") { f ->
                val p = "/vendor/firmware/${f.name}"
                if (Sys.mountedInInit(p)) "${f.name}=mounted"
                else runCatching { QualcommNvm.enableQhs(f.readBytes()); "${f.name}=OK" }.getOrElse { "${f.name}=${it.message}" }
            }
        })

        // 3. btaudio_offload_if.so (QLEA HAL)
        val btao = Sys.initView("/vendor/lib64/btaudio_offload_if.so")
        println("qlea btao    : " + when {
            !btao.isFile -> "missing /vendor/lib64/btaudio_offload_if.so"
            Sys.mountedInInit("/vendor/lib64/btaudio_offload_if.so") -> "mounted (already active)"
            else -> runCatching {
                val s = BtaoQleaPatcher.analyze(btao.readBytes())
                "OK (dynamic: fmt=${s.fmtSites.map { "0x${it.first.toString(16)}" }}, cfg=0x${s.cfgBranchSite.toString(16)}, sp+0x${s.frameDurSpOffset.toString(16)})"
            }.getOrElse { "FAIL (${it.message})" }
        })

        // 4. LE Audio configs & usecaseKvManager.xml
        val cfg = listOf(
            "/apex/com.android.bt/etc/bluetooth/le_audio/audio_set_configurations.json",
            "/apex/com.android.btservices/etc/bluetooth/le_audio/audio_set_configurations.json",
        ).firstOrNull { Sys.initView(it).isFile }
        val scn = listOf(
            "/apex/com.android.bt/etc/bluetooth/le_audio/audio_set_scenarios.json",
            "/apex/com.android.btservices/etc/bluetooth/le_audio/audio_set_scenarios.json",
        ).firstOrNull { Sys.initView(it).isFile }
        println("le audio cfg : cfg=${cfg ?: "missing"}, scn=${scn ?: "missing"}")
        val kvXml = if (Sys.initView("/vendor/etc/usecaseKvManager.xml").isFile) {
            "/vendor/etc/usecaseKvManager.xml"
        } else {
            Sys.initView("/vendor/etc/audio").listFiles()?.sortedBy { it.name }
                ?.firstOrNull { it.isDirectory && File(it, "usecaseKvManager.xml").isFile }
                ?.let { "/vendor/etc/audio/${it.name}/usecaseKvManager.xml" }
        }
        val qleaXmlTemplate = profile?.file(moduleDir, "qlea.json")?.takeIf { it.isFile }
            ?.let { runCatching { QleaProfile.parse(it.readText()) }.getOrNull() }
        println("usecase kv   : " + when {
            kvXml == null -> "missing usecaseKvManager.xml"
            Sys.mountedInInit(kvXml) -> "$kvXml mounted (already active)"
            qleaXmlTemplate == null -> "$kvXml (no qlea.json template)"
            else -> runCatching {
                qleaXmlTemplate.patchUsecaseKvManager(Sys.initView(kvXml).readText())
                "OK ($kvXml)"
            }.getOrElse { "FAIL ($kvXml: ${it.message})" }
        })

        // 5. Bluetooth.apk (semantic smali)
        val apkPath = listOf("/apex/com.android.bt/app", "/apex/com.android.btservices/app").firstNotNullOfOrNull { apex ->
            Sys.initView(apex).listFiles()?.firstOrNull { it.isDirectory && it.name.startsWith("Bluetooth") }
                ?.let { dir -> File(dir, "Bluetooth.apk").takeIf { it.isFile }?.let { "$apex/${dir.name}/Bluetooth.apk" } }
        }
        println("bluetooth.apk: " + if (apkPath == null) "not found" else {
            val pid = runCatching { Os.getpid() }.getOrDefault(0)
            val tmp = File("/data/local/tmp/.shz_probe_dex.$pid")
            try {
                runCatching {
                    DexPatcher.patchSemantic(ApkRewriter.read(Sys.initView(apkPath).readBytes(), "classes.dex"), tmp)
                    val n = SemanticDexPatcher.ALL.size
                    "OK (semantic $n/$n classes, path=$apkPath)"
                }.getOrElse { "FAIL (${it.message})" }
            } finally {
                tmp.deleteRecursively()
            }
        })

        // 6. libbluetooth_jni.so QLEA hooks (profiled bytes, or ported by QleaJniPatcher)
        val jniPath = listOf(
            "/apex/com.android.bt/lib64/libbluetooth_jni.so",
            "/apex/com.android.btservices/lib64/libbluetooth_jni.so",
        ).firstOrNull { Sys.initView(it).isFile }
        println("qlea jni     : " + when {
            jniPath == null -> "libbluetooth_jni.so not found"
            qleaXmlTemplate == null -> "no qlea.json template in the module"
            else -> runCatching {
                val bytes = Sys.initView(jniPath).readBytes()
                val t0 = System.nanoTime()
                val out = QleaJniPatcher.patch(bytes, qleaXmlTemplate.jni)
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (Sys.sha256(bytes) == qleaXmlTemplate.jni.stockSha256) {
                    // Self-check of the port on the template build: it must give the reviewed bytes.
                    val same = out.contentEquals(qleaXmlTemplate.patchElf(qleaXmlTemplate.jni, bytes))
                    "OK (profiled build; dynamic port ${if (same) "identical" else "DIFFERS"}, ${ms} ms)"
                } else {
                    "OK (ported: ${QleaJniPatcher.WINDOWS.size} windows matched, patched sha=${Sys.sha256(out).take(12)}, ${ms} ms)"
                }
            }.getOrElse { "FAIL (${it.message})" }
        })

        // 7. aptX targets (profiled edits, or moved by AptxPort)
        val aptxBundle = dev.shizuka.galaxy.root.AptxFeature.resolveAptxBundle(
            moduleDir = moduleDir,
            profile = profile,
            detectedHal = btHal.kind,
            jniShaProvider = { jniPath?.let { p -> Sys.initView(p).takeIf { it.isFile }?.let(Sys::sha256) } },
            halShaProvider = { k ->
                val p = when (k) {
                    dev.shizuka.galaxy.root.BtAudioHal.Kind.SEH -> dev.shizuka.galaxy.root.BtAudioHal.SEH_LIB
                    dev.shizuka.galaxy.root.BtAudioHal.Kind.AOSP -> dev.shizuka.galaxy.root.BtAudioHal.AOSP_LIB
                    else -> null
                }
                p?.let { Sys.initView(it).takeIf { f -> f.isFile }?.let(Sys::sha256) }
            },
        )
        val aptxJson = aptxBundle.file.takeIf { it.isFile }
        val aptx = aptxJson?.let { runCatching { AptxProfile.parse(it.readText()) }.getOrNull() }
        println("aptx bundle  : ${aptxBundle.id ?: "legacy (native/aptx.json)"}")
        if (aptx == null) println("aptx         : " + if (aptxJson == null) "no aptx.json in the module" else "aptx.json is unreadable")
        for (t in aptx?.targets.orEmpty()) {
            val meta = aptx!!.metadataVa
            val path = if (t.key == "jni") jniPath ?: t.path else t.path
            println("aptx ${t.key.padEnd(8)}: " + when {
                t.key == "hal" && btHal.kind == dev.shizuka.galaxy.root.BtAudioHal.Kind.BOTH ->
                    "unsupported (both Samsung SEH and AOSP HAL services registered)"
                t.key == "hal" &&
                    btHal.kind == dev.shizuka.galaxy.root.BtAudioHal.Kind.AOSP &&
                    dev.shizuka.galaxy.root.BtAudioHal.kindOfProfile(aptx.halKind, t.path) == dev.shizuka.galaxy.root.BtAudioHal.Kind.SEH ->
                    "unsupported (device uses AOSP HAL; module payload targets Samsung SEH)"
                t.key == "hal" &&
                    btHal.kind == dev.shizuka.galaxy.root.BtAudioHal.Kind.SEH &&
                    dev.shizuka.galaxy.root.BtAudioHal.kindOfProfile(aptx.halKind, t.path) == dev.shizuka.galaxy.root.BtAudioHal.Kind.AOSP ->
                    "unsupported (device uses Samsung SEH HAL; module payload targets AOSP HAL)"
                !Sys.initView(path).isFile -> "$path not found"
                Sys.mountedInInit(path) -> "$path is mounted (aptX applied); turn it off to probe"
                else -> runCatching {
                    val bytes = Sys.initView(path).readBytes()
                    val payload = File(aptxBundle.dir, t.payload).readBytes()
                    val t0 = System.nanoTime()
                    val out = AptxPort.patch(bytes, payload, t, meta)
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    if (Sys.sha256(bytes) == t.stockSha256) {
                        val same = out.sha256 == AppendPatcher.patch(bytes, payload, t, meta).sha256
                        "OK (profiled build; port ${if (same) "identical" else "DIFFERS"}, ${ms} ms)"
                    } else {
                        "OK (ported: ${t.port?.windows?.size} windows matched, patched sha=${out.sha256.take(12)}, ${ms} ms)"
                    }
                }.getOrElse { "FAIL (${it.message})" }
            })
        }

        // 8. Native .so fingerprints (aptx & qlea JNI)
        for (p in listOf(
            "/apex/com.android.bt/lib64/libbluetooth_jni.so",
            "/apex/com.android.btservices/lib64/libbluetooth_jni.so",
            dev.shizuka.galaxy.root.BtAudioHal.SEH_LIB,
            dev.shizuka.galaxy.root.BtAudioHal.AOSP_LIB,
        )) {
            val f = Sys.initView(p)
            if (f.isFile) {
                println("binary       : $p sha256=${Sys.sha256(f)}")
            }
        }
        return 0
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
                tries > 20 -> {
                    System.err.println("shizuka: A2DP proxy timeout")
                    bridge.close()
                    Looper.getMainLooper().quit()
                }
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
        } catch (e: IOException) {
            System.err.println("shizuka: patch-gsl: ${e.message}")
            1
        } catch (e: JSONException) {
            System.err.println("shizuka: patch-gsl: invalid profile json: ${e.message}")
            1
        }
    }
}
