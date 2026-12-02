// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.RootFiles
import java.io.File
import java.io.IOException

/**
 * Powers the Bluetooth controller down and up again, so the Bluetooth HAL
 * downloads the controller firmware and NVM afresh (it does so at every
 * power-up). Used by the features that replace those files (qhs,
 * controller_fw), as the old module's qhs-nvm.sh did.
 *
 * BLE "always scanning" off for the moment, Bluetooth off, the Bluetooth
 * process stopped so the HAL closes and the controller powers down even if
 * BLE stays in use (BLE_ON keeps it up otherwise), Bluetooth on, the setting
 * back. The setting is kept in a file until restored, so a helper that died
 * part way puts it back at its next start.
 */
class RadioCycle(private val adapter: () -> BluetoothAdapter?) {
    private val scanFile = File(Paths.STATE_DIR, "qhs-scan")

    init {
        if (scanFile.isFile) runCatching { restoreScan() }
    }

    fun run() {
        val wasOn = Sys.bluetoothState() == "ON"
        val scan = Sys.run("settings", "get", "global", SCAN).text.trim()
        RootFiles.writeAtomic(scanFile, "$scan\n", 0b110_000_000)
        try {
            Sys.check("settings", "put", "global", SCAN, "0")
            if (!Sys.setBluetooth(false)) throw IOException("Bluetooth did not turn off")
            Sys.bluetoothPid()?.let { bt ->
                Sys.run("kill", "-TERM", bt.toString())
                val end = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < end && File("/proc/$bt").exists()) Thread.sleep(200)
            }
            if (wasOn && !Sys.setBluetooth(true, 35_000)) throw IOException("Bluetooth did not turn back on")
        } finally {
            restoreScan()
            // A failure part way must not leave Bluetooth off.
            if (wasOn && Sys.bluetoothState() != "ON") Sys.setBluetooth(true, 35_000)
        }
    }

    private fun restoreScan() {
        val v = scanFile.readText().trim()
        if (v == "0" || v == "1") Sys.check("settings", "put", "global", SCAN, v)
        else Sys.run("settings", "delete", "global", SCAN)
        scanFile.delete()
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

    companion object {
        private const val SCAN = "ble_scan_always_enabled"
    }
}
