// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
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
                if (r != null) parse(r)?.let { return it } ?: run { last = IOException("unexpected reply ${r.hex()}") }
            }
            Thread.sleep(1000)
        }
        throw IOException("controller unreadable: ${last?.message ?: "Bluetooth is not on"}")
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
