// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import dev.shizuka.galaxy.core.RootFiles
import java.io.File
import java.io.IOException

/**
 * Reads the Bluetooth controller through vendor commands, for the features
 * that replace its firmware or NVM (qhs, controller_fw). Bringing those live
 * is a controller power cycle (RestartPlan.controller).
 */
class RadioCycle(private val adapter: () -> BluetoothAdapter?) {
    /** Why the controller cannot be power-cycled and read now (needs [halService] and the Bluetooth service), or null. */
    fun notReadyReason(halService: String): String? = Sys.bluetoothNotReady() ?: when {
        Sys.servicePid(halService) == null -> "the Bluetooth HAL is not running"
        adapter() == null -> "the Bluetooth service is not reachable"
        else -> null
    }

    /** Vendor command [ocf]'s command-complete payload, retried while Bluetooth settles. */
    fun <T : Any> readController(ocf: Int, parse: (ByteArray) -> T?): T {
        var last: Throwable? = null
        repeat(10) {
            val a = adapter()
            if (a != null && a.isEnabled) {
                val r = runCatching { HciVendor.command(a, ocf, ByteArray(0), 5_000) }.onFailure { last = it }.getOrNull()
                if (r != null) parse(r)?.let { return it } ?: run { last = IOException("unexpected reply ${r.toHex()}") }
            }
            Thread.sleep(1000)
        }
        throw IOException("controller unreadable: ${last?.message ?: "Bluetooth is not on"}")
    }

    companion object {
        fun halService(preferred: String): String = when {
            RootFiles.systemProperty("init.svc.$preferred").isNotEmpty() -> preferred
            RootFiles.systemProperty("init.svc.vendor.bluetooth-aidl-qti").isNotEmpty() -> "vendor.bluetooth-aidl-qti"
            RootFiles.systemProperty("init.svc.vendor.bluetooth-1-1-qti").isNotEmpty() -> "vendor.bluetooth-1-1-qti"
            else -> preferred
        }

        /** Discovers all board NVM files for this controller (e.g. /vendor/firmware/hmtnv20.b*). */
        fun nvmTargets(defaultTarget: String): List<String> {
            val dir = File(defaultTarget).parent ?: return listOf(defaultTarget)
            val prefix = File(defaultTarget).name.substringBeforeLast('.') + ".b"
            val found = Sys.initView(dir).listFiles()
                ?.filter { it.isFile && it.name.startsWith(prefix) }
                ?.map { "$dir/${it.name}" }
                ?.sorted()
                .orEmpty()
            return if (found.isNotEmpty()) found else listOf(defaultTarget)
        }
    }
}
