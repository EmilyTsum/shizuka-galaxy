// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.system.Os
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.patch.GslPatcher
import dev.shizuka.galaxy.patch.GslProfiles
import java.io.File
import org.json.JSONObject

class Unsupported(message: String) : Exception(message)

/** How one feature is built from the device's own files and brought live (design #5-#7). */
interface FeatureSpec {
    val id: FeatureId

    /** init service restarted to load the mounted files. */
    val service: String

    /** Null when this device's stock files can be patched, else why not. Cheap enough to call at start. */
    fun unsupportedReason(): String?

    /** Patches the stock files into [outDir]. Targets must not be mounted. Throws [Unsupported]. */
    fun build(outDir: File): List<FeatureMount>

    /** Whether the feature is loaded in the restarted service process. */
    fun isLive(pid: Int): Boolean
}

/** quality_lock: libar-gsl.so with native/qlock appended (GslPatcher), loaded by the audio HAL. */
class QualityLockFeature(moduleDir: File, profile: DeviceProfile) : FeatureSpec {
    override val id = FeatureId.QUALITY_LOCK
    override val service = profile.audioHalService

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
        outDir.mkdirs()
        Os.chmod(outDir.path, 0b111_101_101)
        val out = File(outDir, t.substringAfterLast('/'))
        val tmp = File(outDir, ".${out.name}.tmp")
        tmp.writeBytes(result.bytes)
        Os.chown(tmp.path, 0, 0)
        Os.chmod(tmp.path, 0b110_100_100)
        val label = Sys.label(stockFile)
        dev.shizuka.galaxy.core.RootFiles.setLabel(tmp, label)
        if (!tmp.renameTo(out)) throw java.io.IOException("rename failed: $out")
        return listOf(FeatureMount(t, stockSha, out.path, result.report.patchedSha256, label))
    }

    override fun isLive(pid: Int): Boolean {
        repeat(20) {
            if (runCatching { QlockState.locate(pid) }.getOrNull() != null) return true
            Thread.sleep(250)
        }
        return false
    }
}
