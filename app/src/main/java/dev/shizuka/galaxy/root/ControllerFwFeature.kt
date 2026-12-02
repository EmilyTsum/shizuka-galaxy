// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.patch.ControllerFwProfile
import java.io.File
import java.io.IOException

/**
 * controller_fw: another phone's patch firmware for the same Bluetooth
 * controller (profiles/<id>/controller-fw.json), with that phone's NVM fitted
 * to this board. On the S25 this is Xiaomi 14's Hamilton patch: aptX
 * Adaptive no longer drops out at encoder level changes, and Xiaomi's NVM
 * has QHS on (so the qhs feature is not needed alongside it).
 *
 * The firmware is not redistributed (design #7): the user copies the
 * source phone's files into the profile's source directory, and they are
 * checked against the profile's hashes. Both files are bind-mounted in
 * init's namespace, by the helper after boot like every feature. Brought
 * live by powering the controller down and up (RadioCycle).
 */
class ControllerFwFeature(
    moduleDir: File,
    profile: DeviceProfile,
    private val adapter: () -> BluetoothAdapter?,
) : FeatureSpec {
    override val id = FeatureId.CONTROLLER_FW
    override val watches = listOf<Watch>(BluetoothWatch)

    private val profileFile = File(moduleDir, "profiles/${profile.id}/controller-fw.json")
    private val fw: ControllerFwProfile? = runCatching { ControllerFwProfile.parse(profileFile.readText()) }.getOrNull()
    private val radio = RadioCycle(adapter)

    private fun source(name: String) = File(fw!!.sourceDir, name)

    override fun unsupportedReason(): String? {
        val p = fw ?: return if (profileFile.isFile) "controller-fw.json is unreadable" else "no controller firmware profile for this device"
        if (RootFiles.systemProperty(p.socProperty) != p.socValue) return "not a ${p.socValue} Bluetooth controller"
        for (f in listOf(p.firmware, p.nvm)) {
            val src = source(f.source)
            if (!src.isFile) return "copy ${f.source} from ${p.sourceName} to ${p.sourceDir}"
            if (Sys.sha256(src) != f.sourceSha256) return "${src.path} is not the profiled file"
            val stock = Sys.initView(f.target)
            if (!stock.isFile) return "${f.target} not found"
        }
        // Mounted: ours while applied (FeatureManager refuses targets another feature holds).
        if (listOf(p.firmware, p.nvm).all { Sys.mountedInInit(it.target) }) return null
        for (f in listOf(p.firmware, p.nvm)) {
            if (Sys.mountedInInit(f.target)) return "${f.target} already has a mount (turn qhs off first)"
            if (Sys.sha256(Sys.initView(f.target)) != f.stockSha256) return "${f.target} is not the profiled stock file"
        }
        return null
    }

    override fun notReadyReason(): String? {
        val p = fw ?: return null
        if (RootFiles.systemProperty("sys.boot_completed") != "1") return "waiting for boot to complete"
        if (Sys.bluetoothState() != "ON") return "turn Bluetooth on first"
        if (Sys.servicePid(p.halService) == null) return "the Bluetooth HAL is not running"
        if (adapter() == null) return "the Bluetooth service is not reachable"
        return null
    }

    override fun build(outDir: File): List<FeatureMount> {
        val p = fw ?: throw Unsupported("no controller firmware profile for this device")
        for (f in listOf(p.firmware, p.nvm)) if (Sys.mountedInInit(f.target)) throw Unsupported("${f.target} already has a mount")
        val fwStock = Sys.initView(p.firmware.target)
        if (Sys.sha256(fwStock) != p.firmware.stockSha256) throw Unsupported("${p.firmware.target} is not the profiled stock file")
        val fwBytes = source(p.firmware.source).readBytes()
        if (Sys.sha256(fwBytes) != p.firmware.sourceSha256) throw Unsupported("${p.firmware.source} is not the profiled file")
        val nvStock = Sys.initView(p.nvm.target)
        val merged = runCatching { p.mergeNvm(nvStock.readBytes(), source(p.nvm.source).readBytes()) }
            .getOrElse { throw Unsupported(it.message ?: "NVM mismatch") }
        val fwLabel = Sys.label(fwStock)
        val nvLabel = Sys.label(nvStock)
        val fwOut = writePayload(outDir, p.firmware.target.substringAfterLast('/'), fwBytes, fwLabel)
        val nvOut = writePayload(outDir, p.nvm.target.substringAfterLast('/'), merged, nvLabel)
        return listOf(
            FeatureMount(p.firmware.target, p.firmware.stockSha256, fwOut.path, p.firmware.sourceSha256, fwLabel),
            FeatureMount(p.nvm.target, p.nvm.stockSha256, nvOut.path, p.mergedNvmSha256, nvLabel),
        )
    }

    override val restartPlan = RestartPlan(bluetooth = true, controller = true)

    /**
     * The HAL sees the payloads, and the controller reports QHS, which only
     * the new NVM turns on: a controller still running the stock files, or
     * one that rejected the NVM, does not.
     */
    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val p = fw ?: return false
        val hal = Sys.servicePid(p.halService) ?: return false
        if (mounts.any { Sys.sha256(Sys.view(hal, it.target)) != it.payloadSha256 }) return false
        if (!radio.readController(p.ocf) { p.qhsOn(it) }) throw IOException("the controller does not report QHS after loading the new NVM")
        return true
    }
}
