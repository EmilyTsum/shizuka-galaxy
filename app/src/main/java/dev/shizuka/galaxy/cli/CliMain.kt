// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.cli

import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.ModuleStatus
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
  lock       quality lock per earbud and mode  (not implemented yet)
  feature    enable or disable features        (not implemented yet)
  trial      confirm or roll back a trial      (not implemented yet)
  version    print the version

developer:
  dev patch-gsl <stock.so> <payload.elf> <profile.json> <out.so>
             build a quality-lock libar-gsl.so (does not install it)
  dev qlock-state <pid>
             read the quality lock record from the audio HAL process"""

    @JvmStatic
    fun main(args: Array<String>) {
        val json = "--json" in args
        val rest = args.filter { it != "--json" }
        val code = when (rest.firstOrNull()) {
            "status" -> status(json)
            "version" -> { println(BuildConfig.VERSION_NAME); 0 }
            "dev" -> dev(rest.drop(1))
            "codec", "lock", "feature", "trial" -> {
                System.err.println("shizuka: '${rest[0]}' is not implemented yet")
                2
            }
            null, "-h", "--help", "help" -> { println(USAGE); 0 }
            else -> { System.err.println("shizuka: unknown command '${rest[0]}'\n\n$USAGE"); 64 }
        }
        exitProcess(code)
    }

    private fun status(json: Boolean): Int {
        val s = ModuleStatus.read()
        if (json) {
            println(s.toJson().toString())
        } else {
            val module = when {
                s.moduleVersion == null -> "not installed"
                s.moduleEnabled -> s.moduleVersion
                else -> "${s.moduleVersion} (disabled)"
            }
            println("module   : $module")
            println("helper   : ${if (s.helperRunning) "running" else "stopped"}")
            if (s.oldModulePresent) println("warning  : old module s25_aptx_adaptive is still installed")
        }
        return 0
    }

    private fun dev(args: List<String>): Int {
        if (args.firstOrNull() == "qlock-state" && args.size == 2) {
            val state = dev.shizuka.galaxy.core.QlockState.read(args[1].toInt())
            if (state == null) {
                System.err.println("shizuka: no quality lock record in process ${args[1]}")
                return 1
            }
            println(state.toJson().toString())
            return 0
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
