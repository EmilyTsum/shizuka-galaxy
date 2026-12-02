// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.cli

import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.LockMode
import dev.shizuka.galaxy.core.ModuleStatus
import dev.shizuka.galaxy.core.QualityLockSettings
import dev.shizuka.galaxy.root.HelperMain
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
  status     module, helper and codec state
  codec      select codec and format          (not implemented yet)
  lock       show quality lock settings
  lock <address|active> <hq96|hq48|lossless> <0-5>
             set the lock level for one earbud and mode (0 = off)
  feature    enable or disable features        (not implemented yet)
  trial      confirm or roll back a trial      (not implemented yet)
  version    print the version

developer:
  dev patch-gsl <stock.so> <payload.elf> <profile.json> <out.so>
             build a quality-lock libar-gsl.so (does not install it)
  dev qlock-state <pid>
             read the quality lock record from the audio HAL process
  dev a2dp-restart [hold-ms]
             suspend and resume A2DP so the HAL reopens the stream"""

    @JvmStatic
    fun main(args: Array<String>) {
        val json = "--json" in args
        val rest = args.filter { it != "--json" }
        val code = when (rest.firstOrNull()) {
            "status" -> status(json)
            "version" -> { println(BuildConfig.VERSION_NAME); 0 }
            "dev" -> dev(rest.drop(1))
            "lock" -> lock(rest.drop(1), json)
            "codec", "feature", "trial" -> {
                System.err.println("shizuka: '${rest[0]}' is not implemented yet")
                2
            }
            null, "-h", "--help", "help" -> { println(USAGE); 0 }
            else -> { System.err.println("shizuka: unknown command '${rest[0]}'\n\n$USAGE"); 64 }
        }
        exitProcess(code)
    }

    private fun helperStatus(): JSONObject? =
        HelperMain.STATUS_FILE.takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

    private fun status(json: Boolean): Int {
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
        println("device   : " + if (dev == null) "no active A2DP device" else
            "${dev.optString("name")} ${dev.getString("address")}  type ${dev.getInt("codec_type")}, " +
                "${dev.getInt("sample_rate_hz")} Hz / ${dev.getInt("bits_per_sample")} bit")
        val q = h.getJSONObject("quality_lock")
        val mode = q.opt("mode").takeIf { it is String } ?: "not lockable"
        println("lock     : $mode, level ${q.getInt("level")}" + (if (q.getInt("level") == 0) " (off)" else "") +
            ", graph ${q.optString("graph", "none")}, restarts ${q.optInt("restarts")}")
        val hook = h.optJSONObject("hal_hook")
        println("hal hook : " + if (hook == null) "not loaded" else
            "last ${hook.getString("last_result")}, applied ${hook.getLong("applied")}, " +
                "rate mismatch ${hook.getLong("rate_mismatch")}, failed ${hook.getLong("failed")}")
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
        if (args.firstOrNull() == "qlock-state" && args.size == 2) {
            val state = runCatching { dev.shizuka.galaxy.core.QlockState.read(args[1].toInt()) }.getOrNull()
            if (state == null) {
                System.err.println("shizuka: no quality lock record in process ${args[1]}")
                return 1
            }
            println(state.toJson().toString())
            return 0
        }
        if (args.firstOrNull() == "a2dp-restart" && args.size <= 2) {
            val (s, r) = dev.shizuka.galaxy.root.A2dpRestart.restart(args.getOrNull(1)?.toLong() ?: 300)
            println("suspend $s resume $r phone_state ${dev.shizuka.galaxy.root.A2dpRestart.phoneState()}")
            return if (s == 0 && r == 0) 0 else 1
        }
        if (args.firstOrNull() != "patch-gsl" || args.size != 5) {
            System.err.println("usage: shizuka dev patch-gsl <stock.so> <payload.elf> <profile.json> <out.so>")
            return 64
        }
        val (stockPath, payloadPath, profilePath, outPath) = args.drop(1)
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
