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
 * init's and zygote64's namespaces) and libsehbluetooth_audio_session_aidl.so
 * (audio HAL, init's namespace), and sets the Bluetooth codec properties.
 *
 * Bringing it live: Bluetooth off, restart the audio HAL, stop the Bluetooth
 * process (it is forked again from zygote64 with the mounts), Bluetooth on.
 * Like every feature it is applied by the helper after boot. Mounting it
 * before a soft reboot made the restarted system_server take the patched
 * APK for an update and drop the Bluetooth app's runtime permissions.
 */
class AptxFeature(private val moduleDir: File, private val profile: DeviceProfile) : FeatureSpec {
    override val id = FeatureId.APTX
    private val halService = profile.audioHalService
    override val watches = listOf(ServiceWatch(halService), BluetoothWatch)

    private val aptxFile = File(moduleDir, "native/aptx.json")
    private val aptx: AptxProfile? = runCatching { AptxProfile.parse(aptxFile.readText()) }.getOrNull()
    private val propsFile = File(Paths.STATE_DIR, "aptx-properties.json")

    override fun unsupportedReason(): String? {
        val a = aptx ?: return if (aptxFile.isFile) "native/aptx.json is unreadable" else "no aptX patch for this device"
        for (t in a.targets) {
            if (!File(moduleDir, "native/${t.payload}").isFile) return "native/${t.payload} is missing from the module"
        }
        if (!File(moduleDir, "profiles/${profile.id}/${a.apk.edits}").isFile) return "${a.apk.edits} is missing from the module"
        val files = a.targets.map { it.path to it.stockSha256 } + (a.apk.path to a.apk.stockSha256)
        for ((path, sha) in files) {
            val f = Sys.initView(path)
            if (!f.isFile) return "$path not found"
            if (Sys.mountedInInit(path)) continue // ours while applied
            if (Sys.sha256(f) != sha) return "$path is not the profiled build"
        }
        return null
    }

    override fun notReadyReason(): String? {
        if (RootFiles.systemProperty("sys.boot_completed") != "1") return "waiting for boot to complete"
        if (Sys.bluetoothState() != "ON") return "turn Bluetooth on first"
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
            val result = AppendPatcher.patch(
                stock(t.path, t.stockSha256, t.namespaces),
                File(moduleDir, "native/${t.payload}").readBytes(), t, a.metadataVa,
            )
            val label = Sys.label(Sys.initView(t.path))
            val out = writePayload(outDir, t.path.substringAfterLast('/'), result.bytes, label)
            mounts += FeatureMount(t.path, t.stockSha256, out.path, result.sha256, label, t.namespaces)
        }
        val apkStock = stock(a.apk.path, a.apk.stockSha256, a.apk.namespaces)
        val edits = DexPatcher.parse(File(moduleDir, "profiles/${profile.id}/${a.apk.edits}").readText())
        val dex = DexPatcher.patch(ApkRewriter.read(apkStock, "classes.dex"), edits, File(outDir, "work"))
        val apk = ApkRewriter.rewrite(apkStock, mapOf("classes.dex" to dex))
        val label = Sys.label(Sys.initView(a.apk.path))
        val out = writePayload(outDir, a.apk.path.substringAfterLast('/'), apk, label)
        mounts += FeatureMount(a.apk.path, a.apk.stockSha256, out.path, Sys.sha256(apk), label, a.apk.namespaces)
        return mounts
    }

    override fun restart(on: Boolean) {
        val wasOn = Sys.bluetoothState() == "ON"
        try {
            if (!Sys.setBluetooth(false)) throw IOException("Bluetooth did not turn off")
            if (on) setProperties() else restoreProperties()
            Sys.restartService(halService)
            val bt = Sys.bluetoothPid()
            if (bt != null) {
                Sys.run("kill", "-TERM", bt.toString())
                val end = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < end && File("/proc/$bt").exists()) Thread.sleep(200)
            }
            if (wasOn && !Sys.setBluetooth(true, 35_000)) throw IOException("Bluetooth did not turn back on")
        } finally {
            // A failure part way must not leave Bluetooth off.
            if (wasOn && Sys.bluetoothState() != "ON") Sys.setBluetooth(true, 35_000)
        }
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
