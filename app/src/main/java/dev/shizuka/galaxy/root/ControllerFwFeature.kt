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

    private val profileFile = profile.file(moduleDir, "controller-fw.json")
    private val fw: ControllerFwProfile? = runCatching { ControllerFwProfile.parse(profileFile.readText()) }.getOrNull()
    private val radio = RadioCycle(adapter)

    private fun source(name: String) = File(fw!!.sourceDir, name)

    private fun halService(p: ControllerFwProfile): String = when {
        RootFiles.systemProperty("init.svc.${p.halService}").isNotEmpty() -> p.halService
        RootFiles.systemProperty("init.svc.vendor.bluetooth-aidl-qti").isNotEmpty() -> "vendor.bluetooth-aidl-qti"
        RootFiles.systemProperty("init.svc.vendor.bluetooth-1-1-qti").isNotEmpty() -> "vendor.bluetooth-1-1-qti"
        else -> p.halService
    }

    /** Discovers all board NVM files for this controller (e.g. /vendor/firmware/hmtnv20.b*). */
    private fun nvmTargets(p: ControllerFwProfile): List<String> {
        val dir = File(p.nvm.target).parent ?: return listOf(p.nvm.target)
        val prefix = File(p.nvm.target).name.substringBeforeLast('.') + ".b"
        val found = Sys.initView(dir).listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) }
            ?.map { "$dir/${it.name}" }
            ?.sorted()
            .orEmpty()
        return if (found.isNotEmpty()) found else listOf(p.nvm.target)
    }

    override fun unsupportedReason(): String? {
        val p = fw ?: return if (profileFile.isFile) "controller-fw.json is unreadable" else "no controller firmware profile for this device"
        if (RootFiles.systemProperty(p.socProperty) != p.socValue) return "not a ${p.socValue} Bluetooth controller"
        for (f in listOf(p.firmware, p.nvm)) {
            val src = source(f.source)
            if (!src.isFile) return "copy ${f.source} from ${p.sourceName} to ${p.sourceDir}"
        }
        val fwStock = Sys.initView(p.firmware.target)
        if (!fwStock.isFile) return "${p.firmware.target} not found"
        val targets = nvmTargets(p)
        if (targets.none { Sys.initView(it).isFile }) return "${p.nvm.target} not found"
        val fwSha = Sys.sha256(source(p.firmware.source))
        val nvSha = Sys.sha256(source(p.nvm.source))
        if (p.matchSources(fwSha, nvSha) == null) {
            return "${p.sourceDir} does not contain a matched profiled ${p.firmware.source}/${p.nvm.source} pair"
        }
        // Mounted: ours while applied (FeatureManager refuses targets another feature holds).
        if (Sys.mountedInInit(p.firmware.target) && targets.any { Sys.mountedInInit(it) }) return null
        if (Sys.mountedInInit(p.firmware.target) || targets.any { Sys.mountedInInit(it) }) {
            return "${p.nvm.target} already has a mount (turn qhs off first)"
        }
        return null
    }

    override fun notReadyReason(): String? = fw?.let { radio.notReadyReason(halService(it)) }

    override fun build(outDir: File): List<FeatureMount> {
        val p = fw ?: throw Unsupported("no controller firmware profile for this device")
        val targets = nvmTargets(p)
        if (Sys.mountedInInit(p.firmware.target)) throw Unsupported("${p.firmware.target} already has a mount")
        for (t in targets) if (Sys.mountedInInit(t)) throw Unsupported("$t already has a mount")
        val fwStock = Sys.initView(p.firmware.target)
        if (!fwStock.isFile) throw Unsupported("${p.firmware.target} not found")
        val fwStockSha = Sys.sha256(fwStock)
        val fwBytes = source(p.firmware.source).readBytes()
        val nvBytes = source(p.nvm.source).readBytes()
        val matched = p.matchSources(Sys.sha256(fwBytes), Sys.sha256(nvBytes))
            ?: throw Unsupported("${p.sourceDir} does not contain a matched profiled ${p.firmware.source}/${p.nvm.source} pair")
        val fwLabel = Sys.label(fwStock)
        val fwOut = writePayload(outDir, p.firmware.target.substringAfterLast('/'), fwBytes, fwLabel)
        val mounts = mutableListOf(
            FeatureMount(p.firmware.target, fwStockSha, fwOut.path, matched.firmwareSha256, fwLabel),
        )
        // The device's NVM for the board the source was made for; other boards keep the tags where they differ from it.
        val reference = Sys.initView(p.nvm.target).takeIf { it.isFile }?.readBytes()
        for (t in targets) {
            val nvStock = Sys.initView(t)
            if (!nvStock.isFile) continue
            val nvStockBytes = nvStock.readBytes()
            val merged = runCatching { p.mergeNvm(nvStockBytes, nvBytes, reference ?: nvStockBytes) }
                .getOrElse { throw Unsupported("$t: ${it.message ?: "NVM mismatch"}") }
            val nvLabel = Sys.label(nvStock)
            val nvOut = writePayload(outDir, t.substringAfterLast('/'), merged, nvLabel)
            mounts += FeatureMount(t, Sys.sha256(nvStockBytes), nvOut.path, Sys.sha256(merged), nvLabel)
        }
        if (mounts.size < 2) throw Unsupported("no mergeable board NVM found for ${p.socValue}")
        return mounts
    }

    override val restartPlan = RestartPlan(bluetooth = true, controller = true)

    /**
     * The HAL sees the payloads, and the controller reports QHS, which only
     * the new NVM turns on: a controller still running the stock files, or
     * one that rejected the NVM, does not.
     */
    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val p = fw ?: return false
        val hal = Sys.servicePid(halService(p)) ?: return false
        if (mounts.any { Sys.sha256(Sys.view(hal, it.target)) != it.payloadSha256 }) return false
        if (!radio.readController(p.ocf) { p.qhsOn(it) }) throw IOException("the controller does not report QHS after loading the new NVM")
        return true
    }
}
