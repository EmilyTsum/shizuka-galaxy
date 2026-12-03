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
 * whether it took the NVM. Re-applied by the helper after boot.
 */
class QhsFeature(
    moduleDir: File,
    profile: DeviceProfile,
    private val adapter: () -> BluetoothAdapter?,
) : FeatureSpec {
    override val id = FeatureId.QHS
    override val watches = listOf<Watch>(BluetoothWatch)

    private val profileFile = profile.file(moduleDir, "qhs.json")
    private val qhs: QhsProfile? = runCatching { QhsProfile.parse(profileFile.readText()) }.getOrNull()
    private val radio = RadioCycle(adapter)

    private fun halService(q: QhsProfile): String = when {
        RootFiles.systemProperty("init.svc.${q.halService}").isNotEmpty() -> q.halService
        RootFiles.systemProperty("init.svc.vendor.bluetooth-aidl-qti").isNotEmpty() -> "vendor.bluetooth-aidl-qti"
        RootFiles.systemProperty("init.svc.vendor.bluetooth-1-1-qti").isNotEmpty() -> "vendor.bluetooth-1-1-qti"
        else -> q.halService
    }

    /** Discovers all board NVM files for this controller (e.g. /vendor/firmware/hmtnv20.b*). */
    private fun nvmTargets(q: QhsProfile): List<String> {
        val dir = File(q.target).parent ?: return listOf(q.target)
        val prefix = File(q.target).name.substringBeforeLast('.') + ".b"
        val found = Sys.initView(dir).listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) }
            ?.map { "$dir/${it.name}" }
            ?.sorted()
            .orEmpty()
        return if (found.isNotEmpty()) found else listOf(q.target)
    }

    override fun unsupportedReason(): String? {
        val q = qhs ?: return if (profileFile.isFile) "qhs.json is unreadable" else "no QHS profile for this device"
        if (RootFiles.systemProperty(q.socProperty) != q.socValue) return "not a ${q.socValue} Bluetooth controller"
        // controller_fw swaps in firmware and an NVM that already has QHS on.
        if (Sys.mountedInInit(q.firmwarePath)) return "already on with controller_fw (its NVM turns QHS on)"
        val fw = Sys.initView(q.firmwarePath)
        if (!fw.isFile) return "${q.firmwarePath} not found"
        val targets = nvmTargets(q)
        if (targets.none { Sys.initView(it).isFile }) return "${q.target} not found"
        if (targets.any { Sys.mountedInInit(it) }) return null // ours while applied
        // Verify at least one stock NVM parses cleanly and can have QHS enabled.
        val anyPatchable = targets.any { path ->
            val f = Sys.initView(path)
            f.isFile && runCatching { q.patch(f.readBytes()) }.isSuccess
        }
        if (!anyPatchable) return "no patchable Qualcomm TLV NVM found in ${File(q.target).parent}"
        return null
    }

    override fun notReadyReason(): String? = qhs?.let { radio.notReadyReason(halService(it)) }

    override fun build(outDir: File): List<FeatureMount> {
        val q = qhs ?: throw Unsupported("no QHS profile for this device")
        val targets = nvmTargets(q)
        for (t in targets) if (Sys.mountedInInit(t)) throw Unsupported("$t already has a mount")
        val mounts = mutableListOf<FeatureMount>()
        for (t in targets) {
            val stockFile = Sys.initView(t)
            if (!stockFile.isFile) continue
            val stock = stockFile.readBytes()
            val patched = runCatching { q.patch(stock) }.getOrNull() ?: continue
            val label = Sys.label(stockFile)
            val out = writePayload(outDir, t.substringAfterLast('/'), patched, label)
            mounts += FeatureMount(t, Sys.sha256(stock), out.path, Sys.sha256(patched), label)
        }
        if (mounts.isEmpty()) throw Unsupported("no patchable Qualcomm TLV NVM found")
        return mounts
    }

    override val restartPlan = RestartPlan(bluetooth = true, controller = true)

    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val q = qhs ?: return false
        val hal = Sys.servicePid(halService(q)) ?: return false
        if (mounts.any { Sys.sha256(Sys.view(hal, it.target)) != it.payloadSha256 }) return false
        if (!radio.readController(q.ocf) { q.features(it).qhsOn }) {
            throw IOException("controller does not report QHS after loading the patched NVM")
        }
        return true
    }

    /** The controller's feature bits, retried while Bluetooth settles. */
    fun controllerFeatures(): String? {
        val q = qhs ?: return null
        return radio.readController(q.ocf) { q.features(it).hex }
    }
}
