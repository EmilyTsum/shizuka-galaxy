// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.system.Os
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.patch.GslPatcher
import dev.shizuka.galaxy.patch.GslProfiles
import java.io.File
import java.io.IOException
import org.json.JSONObject

class Unsupported(message: String) : Exception(message)

/**
 * A process whose restarts count as crashes of the features that patch it.
 * [crashCount], when known, tells a crash from an ordinary restart.
 */
interface Watch {
    val name: String
    fun pid(): Int?

    /** True when a restart is a crash only if [crashCount] went up; otherwise every restart is one. */
    val countsCrashes: Boolean get() = false
    fun crashCount(): Int? = null
}

class ServiceWatch(private val service: String) : Watch {
    override val name = service
    override fun pid() = Sys.servicePid(service)
}

/** com.android.bluetooth: it also restarts when Bluetooth is toggled, so only bluetooth_manager's crash count counts. */
object BluetoothWatch : Watch {
    override val name = "com.android.bluetooth"
    override fun pid() = Sys.bluetoothPid()
    override val countsCrashes = true
    override fun crashCount() = Sys.bluetoothCrashes()
}

/** How one feature is built from the device's own files and brought live (design #5-#7). */
interface FeatureSpec {
    val id: FeatureId

    val watches: List<Watch>

    /** Null when this device's stock files can be patched, else why not. Cheap enough to call at start. */
    fun unsupportedReason(): String?

    /** Null when the feature can be applied right now, else why not (e.g. Bluetooth is off). */
    fun notReadyReason(): String? = null

    /** Patches the stock files into [outDir]. Targets must not be mounted. Throws [Unsupported]. */
    fun build(outDir: File): List<FeatureMount>

    /**
     * Rebuilds exclusive payloads for an active feature whose settings changed.
     * When [plan] does not restart services, init-mounted targets can be kept from [current].
     */
    fun rebuild(outDir: File, current: List<FeatureMount>, plan: RestartPlan): List<FeatureMount> = build(outDir)

    /** What must restart to load the files after they were mounted or unmounted (see [Restarts]). */
    val restartPlan: RestartPlan

    /** Runs with Bluetooth off during that restart, [on] when the files were mounted (e.g. setting properties). */
    fun whileBluetoothOff(on: Boolean) {}

    /** The namespaces [target] is mounted in now, or null if any; payloads mounted elsewhere are rebuilt. */
    fun namespacesOf(target: String): List<String>? = null

    /** Whether the restarted processes run the payloads in [mounts]. */
    fun isLive(mounts: List<FeatureMount>): Boolean
}

/**
 * Implemented by features that can share a target file (e.g. libbluetooth_jni.so)
 * by layering their patches on top of the stock image in [layerOrder] order.
 *
 * Exclusive targets are built by [FeatureSpec.build] as usual; targets listed in
 * [sharedTargets] are composed and mounted by [FeatureManager] across all active
 * contributors so features can be toggled independently.
 */
interface SharedTargetSpec {
    val sharedTargets: Set<String>
    /** Lower runs first on the stock bytes (in-place byte edits before AppendPatcher). */
    fun layerOrder(target: String): Int
    fun sharedStockSha256(target: String): String
    fun sharedNamespaces(target: String): List<String>
    /** Whether this feature currently wants to apply its layer onto [target]. */
    fun wantsSharedPatch(target: String): Boolean = true
    /** Deterministic digest representing this feature's own layer for confirmation tracking. */
    fun ownContributionSha256(target: String): String
    /** Applies this feature's patch layer onto [bytes] (stock or already layered). */
    fun applySharedLayer(target: String, bytes: ByteArray): ByteArray
}

/** Writes a payload next to the others with the stock file's owner, mode and SELinux label. */
internal fun writePayload(outDir: File, name: String, bytes: ByteArray, label: String): File {
    outDir.mkdirs()
    Os.chmod(outDir.path, 0b111_101_101)
    val out = File(outDir, name)
    if (out.isFile && runCatching { Sys.sha256(out) == Sys.sha256(bytes) && Sys.label(out) == label }.getOrDefault(false)) {
        return out
    }
    val tmp = File(outDir, ".$name.tmp")
    tmp.writeBytes(bytes)
    Os.chown(tmp.path, 0, 0)
    Os.chmod(tmp.path, 0b110_100_100)
    RootFiles.setLabel(tmp, label)
    if (!tmp.renameTo(out)) throw IOException("rename failed: $out")
    return out
}

/** quality_lock: libar-gsl.so with native/qlock appended (GslPatcher), loaded by the audio HAL. */
class QualityLockFeature(moduleDir: File, profile: DeviceProfile) : FeatureSpec {
    override val id = FeatureId.QUALITY_LOCK
    private val service = profile.audioHalService
    override val watches = listOf<Watch>(ServiceWatch(service))

    private val profileFile = File(moduleDir, "profiles/${profile.id}/gsl-quality-lock.json")
    private val payloadFile = File(moduleDir, "native/qlock.elf")
    private val target: String? = runCatching { JSONObject(profileFile.readText()).getString("target") }.getOrNull()

    override fun unsupportedReason(): String? {
        val t = target ?: return "no quality-lock profile for this device"
        if (!payloadFile.isFile) return "native/qlock.elf is missing from the module"
        val stock = Sys.initView(t)
        if (!stock.isFile) return "$t not found"
        if (Sys.mountedInInit(t)) return null // ours while applied; checked again before building
        val sha = Sys.sha256(stock)
        return runCatching { GslProfiles.parse(profileFile.readText(), sha) }.exceptionOrNull()?.let {
            "$t ${sha.take(16)}… is not a profiled build"
        }
    }

    override fun build(outDir: File): List<FeatureMount> {
        val t = target ?: throw Unsupported("no quality-lock profile for this device")
        if (Sys.mountedInInit(t)) throw Unsupported("$t already has a mount")
        val stockFile = Sys.initView(t)
        val stock = stockFile.readBytes()
        val stockSha = Sys.sha256(stock)
        val gsl = runCatching { GslProfiles.parse(profileFile.readText(), stockSha) }
            .getOrElse { throw Unsupported("$t ${stockSha.take(16)}… is not a profiled build") }
        val result = GslPatcher.patch(stock, payloadFile.readBytes(), gsl)
        val label = Sys.label(stockFile)
        val out = writePayload(outDir, t.substringAfterLast('/'), result.bytes, label)
        return listOf(FeatureMount(t, stockSha, out.path, result.report.patchedSha256, label))
    }

    override val restartPlan = RestartPlan(services = setOf(service))

    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val pid = Sys.servicePid(service) ?: return false
        repeat(20) {
            if (runCatching { QlockState.locate(pid) }.getOrNull() != null) return true
            Thread.sleep(250)
        }
        return false
    }
}
