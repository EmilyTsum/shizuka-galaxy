// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.patch.QhsProfile
import java.io.File
import java.io.IOException

/**
 * qhs: Qualcomm High Speed on the Bluetooth controller, which aptX Lossless
 * needs for its link rate (ported from the old module's qhs-nvm.sh). Two
 * bytes of the controller NVM (/vendor/firmware/hmtnv20.b39) are patched and
 * bind-mounted in init's namespace; the Bluetooth HAL sends the NVM to the
 * controller each time the radio powers up.
 *
 * Bringing it live (as the old module did): BLE "always scanning" off for
 * the moment, Bluetooth off, the Bluetooth process stopped so the HAL closes
 * and the controller powers down even if BLE stays in use, Bluetooth on, the
 * setting back. The controller's feature bits (vendor command 0x1d) show
 * whether it took the NVM. Init-only, so post-fs-data mounts it at boot
 * before the HAL first loads the NVM.
 */
class QhsFeature(
    moduleDir: File,
    profile: DeviceProfile,
    private val adapter: () -> BluetoothAdapter?,
) : FeatureSpec {
    override val id = FeatureId.QHS
    override val watches = listOf<Watch>(BluetoothWatch)

    private val profileFile = File(moduleDir, "profiles/${profile.id}/qhs.json")
    private val qhs: QhsProfile? = runCatching { QhsProfile.parse(profileFile.readText()) }.getOrNull()
    private val scanFile = File(Paths.STATE_DIR, "qhs-scan")

    init {
        // A helper that died in the middle of a radio cycle left the BLE scan setting off.
        if (scanFile.isFile) runCatching { restoreScan() }
    }

    override fun unsupportedReason(): String? {
        val q = qhs ?: return if (profileFile.isFile) "qhs.json is unreadable" else "no QHS profile for this device"
        if (RootFiles.systemProperty(q.socProperty) != q.socValue) return "not a ${q.socValue} Bluetooth controller"
        val fw = Sys.initView(q.firmwarePath)
        if (!fw.isFile || Sys.sha256(fw) != q.firmwareSha256) return "${q.firmwarePath} is not the profiled controller firmware"
        val nvm = Sys.initView(q.target)
        if (!nvm.isFile) return "${q.target} not found"
        if (Sys.mountedInInit(q.target)) return null // ours while applied
        if (Sys.sha256(nvm) != q.stockSha256) return "${q.target} is not the profiled NVM"
        return null
    }

    override fun notReadyReason(): String? {
        val q = qhs ?: return null
        if (RootFiles.systemProperty("sys.boot_completed") != "1") return "waiting for boot to complete"
        if (Sys.bluetoothState() != "ON") return "turn Bluetooth on first"
        if (Sys.servicePid(q.halService) == null) return "the Bluetooth HAL is not running"
        if (adapter() == null) return "the Bluetooth service is not reachable"
        return null
    }

    override fun build(outDir: File): List<FeatureMount> {
        val q = qhs ?: throw Unsupported("no QHS profile for this device")
        if (Sys.mountedInInit(q.target)) throw Unsupported("${q.target} already has a mount")
        val stockFile = Sys.initView(q.target)
        val stock = stockFile.readBytes()
        val patched = runCatching { q.patch(stock) }.getOrElse { throw Unsupported(it.message ?: "NVM mismatch") }
        val label = Sys.label(stockFile)
        val out = writePayload(outDir, q.target.substringAfterLast('/'), patched, label)
        return listOf(FeatureMount(q.target, q.stockSha256, out.path, q.patchedSha256, label))
    }

    override fun restart(on: Boolean) {
        val wasOn = Sys.bluetoothState() == "ON"
        val scan = Sys.run("settings", "get", "global", SCAN).text.trim()
        RootFiles.writeAtomic(scanFile, "$scan\n", 0b110_000_000)
        try {
            Sys.check("settings", "put", "global", SCAN, "0")
            if (!Sys.setBluetooth(false)) throw IOException("Bluetooth did not turn off")
            // Other BLE users can keep the stack in BLE_ON with the controller
            // powered; stopping the Bluetooth process closes the HAL either way.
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

    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val q = qhs ?: return false
        val hal = Sys.servicePid(q.halService) ?: return false
        if (mounts.any { Sys.sha256(Sys.view(hal, it.target)) != it.payloadSha256 }) return false
        val hex = controllerFeatures() ?: return false
        if (hex != q.enabledHex) throw IOException("controller features read $hex, not ${q.enabledHex}")
        return true
    }

    /** The controller's feature bits, retried while Bluetooth settles; null if never read. */
    fun controllerFeatures(): String? {
        val q = qhs ?: return null
        var last: Throwable? = null
        repeat(10) {
            val a = adapter()
            if (a != null && a.isEnabled) {
                val f = runCatching { q.features(ControllerFeatures.read(a, q.ocf)) }
                    .onFailure { last = it }.getOrNull()
                if (f?.hex != null) return f.hex
                if (f != null) last = IOException("controller status ${f.status}")
            }
            Thread.sleep(1000)
        }
        throw IOException("controller features unreadable: ${last?.message ?: "Bluetooth is not on"}")
    }

    companion object {
        private const val SCAN = "ble_scan_always_enabled"
    }
}
