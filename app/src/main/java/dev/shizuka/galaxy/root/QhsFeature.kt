// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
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
    private val radio = RadioCycle(adapter)

    override fun unsupportedReason(): String? {
        val q = qhs ?: return if (profileFile.isFile) "qhs.json is unreadable" else "no QHS profile for this device"
        if (RootFiles.systemProperty(q.socProperty) != q.socValue) return "not a ${q.socValue} Bluetooth controller"
        // controller_fw swaps in firmware and an NVM that already has QHS on.
        if (Sys.mountedInInit(q.firmwarePath)) return "already on with controller_fw (its NVM turns QHS on)"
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

    override fun restart(on: Boolean) = radio.run()

    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val q = qhs ?: return false
        val hal = Sys.servicePid(q.halService) ?: return false
        if (mounts.any { Sys.sha256(Sys.view(hal, it.target)) != it.payloadSha256 }) return false
        val hex = controllerFeatures() ?: return false
        if (hex != q.enabledHex) throw IOException("controller features read $hex, not ${q.enabledHex}")
        return true
    }

    /** The controller's feature bits, retried while Bluetooth settles. */
    fun controllerFeatures(): String? {
        val q = qhs ?: return null
        return radio.readController(q.ocf) { q.features(it).hex }
    }
}
