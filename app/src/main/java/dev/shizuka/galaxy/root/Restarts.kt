// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.RootFiles
import java.io.File
import java.io.IOException

/**
 * What a feature needs restarted to load its files (or the stock ones again):
 * init [services] (the audio HAL), the Bluetooth process (forked again from
 * zygote64 with the mounts), and a controller power cycle so the Bluetooth
 * HAL downloads the firmware and NVM afresh. Several features applied
 * together restart each of these once.
 */
data class RestartPlan(
    val services: Set<String> = emptySet(),
    val bluetooth: Boolean = false,
    val controller: Boolean = false,
) {
    operator fun plus(o: RestartPlan) =
        RestartPlan(services + o.services, bluetooth || o.bluetooth || controller || o.controller, controller || o.controller)
}

object Restarts {
    private const val SCAN = "ble_scan_always_enabled"
    private val scanFile = File(Paths.STATE_DIR, "qhs-scan")

    /** A helper that died during a controller power cycle left the BLE scan setting off. */
    fun recover() {
        if (scanFile.isFile) runCatching { restoreScan() }
    }

    /**
     * Without Bluetooth: [whileOff], then the services. With it: Bluetooth off
     * (for a controller power cycle, BLE "always scanning" off first, since
     * BLE_ON keeps the controller powered), [whileOff], the services, the
     * Bluetooth process stopped so the HAL closes, Bluetooth on, the setting
     * back. A failure part way never leaves Bluetooth off.
     */
    fun run(plan: RestartPlan, whileOff: () -> Unit = {}) {
        if (!plan.bluetooth && !plan.controller) {
            whileOff()
            plan.services.forEach { Sys.restartService(it) }
            return
        }
        val before = Sys.bluetoothState()
        val wasOn = before == "ON" || before == "BLE_ON"
        if (plan.controller && !scanFile.isFile) {
            val scan = Sys.run("settings", "get", "global", SCAN).text.trim()
            RootFiles.writeAtomic(scanFile, "$scan\n", 0b110_000_000)
        }
        var restoreAttempted = false
        try {
            if (plan.controller) Sys.check("settings", "put", "global", SCAN, "0")
            if (!Sys.setBluetooth(false)) throw IOException("Bluetooth did not turn off")
            whileOff()
            plan.services.forEach { Sys.restartService(it) }
            Sys.bluetoothPid()?.let { bt ->
                Sys.run("kill", "-TERM", bt.toString())
                val end = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < end && File("/proc/$bt").exists()) Thread.sleep(200)
                if (File("/proc/$bt").exists()) {
                    Sys.run("kill", "-KILL", bt.toString())
                    val killEnd = System.currentTimeMillis() + 3_000
                    while (System.currentTimeMillis() < killEnd && File("/proc/$bt").exists()) Thread.sleep(100)
                }
            }
            if (wasOn) {
                restoreAttempted = true
                if (!Sys.setBluetooth(true, 35_000)) throw IOException("Bluetooth did not turn back on")
            }
        } finally {
            if (plan.controller) runCatching { restoreScan() }
            if (wasOn && !restoreAttempted && Sys.bluetoothState() != "ON") Sys.setBluetooth(true, 35_000)
        }
    }

    private fun restoreScan() {
        val v = scanFile.readText().trim()
        if (v == "0" || v == "1") Sys.check("settings", "put", "global", SCAN, v)
        else Sys.run("settings", "delete", "global", SCAN)
        scanFile.delete()
    }
}
