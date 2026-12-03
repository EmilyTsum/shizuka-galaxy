// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.patch.ApkRewriter
import dev.shizuka.galaxy.patch.AppendPatcher
import dev.shizuka.galaxy.patch.AptxProfile
import dev.shizuka.galaxy.patch.DexPatcher
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * aptx: turns on aptX Adaptive (ported from the old s25_aptx_adaptive module).
 * Patches libbluetooth_jni.so and Bluetooth.apk (Bluetooth app, mounted in
 * zygote64's namespace only) and libsehbluetooth_audio_session_aidl.so
 * (audio HAL, init's namespace), and sets the Bluetooth codec properties.
 * The APK is never in init's namespace: a zygote restarted by a soft reboot
 * would copy it, and the new system_server would take it for an update of
 * the Bluetooth app (a shared-UID system app) and reset its permissions.
 *
 * Bringing it live: Bluetooth off, restart the audio HAL, stop the Bluetooth
 * process (it is forked again from zygote64 with the mounts), Bluetooth on.
 * Like every feature, after a reboot it waits until the user applies it.
 */
class AptxFeature(private val moduleDir: File, private val profile: DeviceProfile) : FeatureSpec, SharedTargetSpec {
    override val id = FeatureId.APTX
    private val halService = profile.audioHalService
    override val watches = listOf(ServiceWatch(halService), BluetoothWatch)

    private val aptxFile = File(moduleDir, "native/aptx.json")
    private val aptx: AptxProfile? = runCatching { AptxProfile.parse(aptxFile.readText()) }.getOrNull()
    private val propsFile = File(Paths.STATE_DIR, "aptx-properties.json")

    private val jniTarget get() = aptx?.targets?.firstOrNull { it.key == "jni" }

    /** Resolves Bluetooth.apk across APEX version directories (e.g. Bluetooth@CP2A... or com.android.btservices). */
    private fun bluetoothApkPath(fallback: String): String {
        if (Sys.initView(fallback).isFile) return fallback
        for (apex in listOf("/apex/com.android.bt/app", "/apex/com.android.btservices/app")) {
            val found = Sys.initView(apex).listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("Bluetooth") }
                ?.sortedBy { it.name }
                ?.firstNotNullOfOrNull { dir ->
                    File(dir, "Bluetooth.apk").takeIf { it.isFile }?.let { "$apex/${dir.name}/Bluetooth.apk" }
                }
            if (found != null) return found
        }
        return fallback
    }

    override val sharedTargets: Set<String> get() = jniTarget?.let { setOf(it.path) } ?: emptySet()

    override fun layerOrder(target: String): Int = 20

    override fun sharedStockSha256(target: String): String =
        jniTarget?.takeIf { it.path == target }?.stockSha256 ?: throw Unsupported("not a shared target: $target")

    override fun sharedNamespaces(target: String): List<String> =
        jniTarget?.takeIf { it.path == target }?.namespaces ?: throw Unsupported("not a shared target: $target")

    override fun ownContributionSha256(target: String): String {
        val t = jniTarget?.takeIf { it.path == target } ?: throw Unsupported("not a shared target: $target")
        return t.testedPatchedSha256 ?: t.payloadSha256
    }

    override fun applySharedLayer(target: String, bytes: ByteArray): ByteArray {
        val a = aptx ?: throw Unsupported("no aptX patch for this device")
        val t = jniTarget?.takeIf { it.path == target } ?: throw Unsupported("not a shared target: $target")
        val payload = File(moduleDir, "native/${t.payload}").readBytes()
        return AppendPatcher.patch(bytes, payload, t, a.metadataVa, checkStockSha = false).bytes
    }

    override fun unsupportedReason(): String? {
        val a = aptx ?: return if (aptxFile.isFile) "native/aptx.json is unreadable" else "no aptX patch for this device"
        for (t in a.targets) {
            if (!File(moduleDir, "native/${t.payload}").isFile) return "native/${t.payload} is missing from the module"
        }
        if (!profile.file(moduleDir, a.apk.edits).isFile) return "${a.apk.edits} is missing from the module"
        for (t in a.targets) {
            val f = Sys.initView(t.path)
            if (!f.isFile) return "${t.path} not found"
            if (Sys.mountedInInit(t.path)) continue // ours while applied
            if (Sys.sha256(f) != t.stockSha256) return "${t.path} is not the profiled build"
        }
        val apkPath = bluetoothApkPath(a.apk.path)
        if (!Sys.initView(apkPath).isFile) return "$apkPath not found"
        return null
    }

    override fun notReadyReason(): String? {
        Sys.bluetoothNotReady()?.let { return it }
        if (Sys.bluetoothPid() == null) return "the Bluetooth process is not running"
        if (Sys.zygotePid() == null) return "zygote64 is not running"
        return null
    }

    override fun build(outDir: File): List<FeatureMount> {
        val a = aptx ?: throw Unsupported("no aptX patch for this device")
        val zygote = Sys.zygotePid() ?: throw Unsupported("zygote64 is not running")
        val mounts = mutableListOf<FeatureMount>()
        fun stock(path: String, sha: String, namespaces: List<String>): ByteArray {
            for (ns in namespaces) {
                val pid = if (ns == FeatureMount.ZYGOTE) zygote else 1
                if (Sys.mountedIn(pid, path)) throw Unsupported("$path already has a mount ($ns)")
            }
            if (FeatureMount.ZYGOTE in namespaces && Sys.sha256(Sys.view(zygote, path)) != sha) {
                throw Unsupported("$path differs between init and zygote64")
            }
            val bytes = Sys.initView(path).readBytes()
            if (Sys.sha256(bytes) != sha) throw Unsupported("$path is not the profiled build")
            return bytes
        }
        for (t in a.targets) {
            if (t.path in sharedTargets) continue
            val result = AppendPatcher.patch(
                stock(t.path, t.stockSha256, t.namespaces),
                File(moduleDir, "native/${t.payload}").readBytes(), t, a.metadataVa,
            )
            val label = Sys.label(Sys.initView(t.path))
            val out = writePayload(outDir, t.path.substringAfterLast('/'), result.bytes, label)
            mounts += FeatureMount(t.path, t.stockSha256, out.path, result.sha256, label, t.namespaces)
        }
        val apkPath = bluetoothApkPath(a.apk.path)
        for (ns in a.apk.namespaces) {
            val pid = if (ns == FeatureMount.ZYGOTE) zygote else 1
            if (Sys.mountedIn(pid, apkPath)) throw Unsupported("$apkPath already has a mount ($ns)")
        }
        val apkStock = Sys.initView(apkPath).readBytes()
        val apkStockSha = Sys.sha256(apkStock)
        val edits = DexPatcher.parse(profile.file(moduleDir, a.apk.edits).readText())
        val dex = DexPatcher.patch(ApkRewriter.read(apkStock, "classes.dex"), edits, File(outDir, "work"))
        val apk = ApkRewriter.rewrite(apkStock, mapOf("classes.dex" to dex))
        val label = Sys.label(Sys.initView(apkPath))
        val out = writePayload(outDir, apkPath.substringAfterLast('/'), apk, label)
        mounts += FeatureMount(apkPath, apkStockSha, out.path, Sys.sha256(apk), label, a.apk.namespaces)
        return mounts
    }

    override val restartPlan = RestartPlan(services = setOf(halService), bluetooth = true)

    override fun whileBluetoothOff(on: Boolean) {
        if (on) setProperties() else restoreProperties()
    }

    override fun namespacesOf(target: String): List<String>? {
        val a = aptx ?: return null
        return a.targets.firstOrNull { it.path == target }?.namespaces
            ?: a.apk.namespaces.takeIf { target == a.apk.path || target == bluetoothApkPath(a.apk.path) }
    }

    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val hal = Sys.servicePid(halService) ?: return false
        val end = System.currentTimeMillis() + 20_000
        var bt: Int? = null
        while (System.currentTimeMillis() < end) {
            bt = Sys.bluetoothPid()?.takeIf { Sys.maps(it, "/libbluetooth_jni.so") }
            if (bt != null) break
            Thread.sleep(500)
        }
        if (bt == null) return false
        for (m in mounts) {
            val pid = if (FeatureMount.ZYGOTE in m.namespaces) bt else hal
            if (Sys.sha256(Sys.view(pid, m.target)) != m.payloadSha256) return false
        }
        // The libraries the processes run are the payloads, not originals loaded
        // before a mount (checked when a boot mount is found already in place).
        return mounts.filter { it.target.endsWith(".so") }.all { m ->
            Sys.mapsFile(if (FeatureMount.ZYGOTE in m.namespaces) bt else hal, m.target, File(m.payload))
        }
    }

    /**
     * Sets the profile's properties, remembering the earlier values so that
     * turning the feature off restores them, unless Android or the user has
     * changed them since.
     */
    private fun setProperties() {
        val a = aptx ?: return
        val saved = JSONArray()
        for (p in a.properties) {
            val existed = Sys.run("getprop").text.lineSequence().any { it.startsWith("[${p.name}]:") }
            val current = RootFiles.systemProperty(p.name)
            val wanted = p.wanted(current)
            if (existed && wanted == current) continue
            saved.put(JSONObject().put("name", p.name).put("existed", existed).put("before", current).put("written", wanted))
            RootFiles.writeAtomic(propsFile, JSONObject().put("properties", saved).toString(2) + "\n", 0b110_000_000)
            Sys.check("setprop", p.name, wanted)
        }
        RootFiles.writeAtomic(propsFile, JSONObject().put("properties", saved).toString(2) + "\n", 0b110_000_000)
    }

    private fun restoreProperties() {
        if (!propsFile.isFile) return
        val saved = JSONObject(propsFile.readText()).getJSONArray("properties")
        for (i in 0 until saved.length()) {
            val s = saved.getJSONObject(i)
            val name = s.getString("name")
            if (RootFiles.systemProperty(name) != s.getString("written")) continue
            Sys.run("setprop", name, if (s.getBoolean("existed")) s.getString("before") else "")
        }
        propsFile.delete()
    }
}
