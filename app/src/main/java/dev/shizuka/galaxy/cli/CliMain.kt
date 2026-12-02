// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.cli

import dev.shizuka.galaxy.BuildConfig
import dev.shizuka.galaxy.core.ModuleStatus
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
  version    print the version"""

    @JvmStatic
    fun main(args: Array<String>) {
        val json = "--json" in args
        val rest = args.filter { it != "--json" }
        val code = when (rest.firstOrNull()) {
            "status" -> status(json)
            "version" -> { println(BuildConfig.VERSION_NAME); 0 }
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
}
