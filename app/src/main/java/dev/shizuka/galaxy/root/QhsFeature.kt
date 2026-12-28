// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.patch.QhsProfile
import dev.shizuka.galaxy.patch.QualcommBtSoc
import java.io.File
import java.io.IOException

/**
 * qhs: Qualcomm High Speed on the Bluetooth controller, which aptX Lossless
 * needs for its link rate (ported from the old module's qhs-nvm.sh). Two
 * bytes of the controller NVM (e.g. Hamilton hmtnv20.b39, Ganges gngbtnv20.b3f) are patched and
 * bind-mounted in init's namespace; the Bluetooth HAL sends the NVM to the
 * controller each time the radio powers up.
 *
 * Bringing it live (as the old module did): BLE "always scanning" off for
 * the moment, Bluetooth off, the Bluetooth process stopped so the HAL closes
 * and the controller powers down even if BLE stays in use, Bluetooth on, the
 * setting back. Hamilton's feature bits (vendor command 0x1d) show whether it
 * took the NVM; Ganges profiles can disable that readback explicitly.
 * Re-applied by the helper after boot.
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

    private data class ResolvedSoc(
        val socName: String,
        val firmwarePaths: List<String>,
        val nvmTargets: List<String>,
        val nvmDir: String,
    )

    private fun resolveSoc(q: QhsProfile): ResolvedSoc? {
        val current = RootFiles.systemProperty(q.socProperty).trim()
        if (!q.discover && current.equals(q.socValue, ignoreCase = true)) {
            return ResolvedSoc(
                socName = current,
                firmwarePaths = listOf(q.firmwarePath),
                nvmTargets = RadioCycle.nvmTargets(q.target),
                nvmDir = File(q.target).parent ?: "/vendor/firmware",
            )
        }
        val soc = QualcommBtSoc.parse(current) ?: return null
        val fwDir = Sys.initView("/vendor/firmware")
        return ResolvedSoc(
            socName = soc.socName,
            firmwarePaths = QualcommBtSoc.findFirmware(soc, fwDir),
            nvmTargets = QualcommBtSoc.findNvms(soc, fwDir),
            nvmDir = "/vendor/firmware",
        )
    }

    override fun unsupportedReason(): String? {
        val q = qhs ?: return if (profileFile.isFile) "qhs.json is unreadable" else "no QHS profile for this device"
        val resolved = resolveSoc(q) ?: return "unsupported Bluetooth controller (${RootFiles.systemProperty(q.socProperty).ifEmpty { "unknown" }})"
        // controller_fw swaps in firmware and an NVM that already has QHS on.
        if (resolved.firmwarePaths.any { Sys.mountedInInit(it) }) {
            return "already on with controller_fw (its NVM turns QHS on)"
        }
        if (resolved.firmwarePaths.none { Sys.initView(it).isFile }) {
            return "no ${resolved.socName} Bluetooth firmware found in ${resolved.nvmDir}"
        }
        val targets = resolved.nvmTargets
        if (targets.none { Sys.initView(it).isFile }) return "no ${resolved.socName} NVM found in ${resolved.nvmDir}"
        if (targets.any { Sys.mountedInInit(it) }) return null // ours while applied
        // Verify at least one stock NVM parses cleanly and can have QHS enabled.
        val anyPatchable = targets.any { path ->
            val f = Sys.initView(path)
            f.isFile && runCatching { q.patch(f.readBytes()) }.isSuccess
        }
        if (!anyPatchable) return "no patchable Qualcomm TLV NVM found in ${resolved.nvmDir}"
        return null
    }

    override fun notReadyReason(): String? = qhs?.let { radio.notReadyReason(RadioCycle.halService(it.halService)) }

    override fun build(outDir: File): List<FeatureMount> {
        val q = qhs ?: throw Unsupported("no QHS profile for this device")
        val resolved = resolveSoc(q) ?: throw Unsupported("unsupported Bluetooth controller")
        val targets = resolved.nvmTargets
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
        val hal = Sys.servicePid(RadioCycle.halService(q.halService)) ?: return false
        if (mounts.any { Sys.sha256(Sys.view(hal, it.target)) != it.payloadSha256 }) return false
        if (q.controllerReadback && !radio.readController(q.ocf) { q.features(it).qhsOn }) {
            throw IOException("controller does not report QHS after loading the patched NVM")
        }
        return true
    }
}
