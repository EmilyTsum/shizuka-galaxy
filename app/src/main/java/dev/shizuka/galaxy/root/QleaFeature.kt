// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import android.system.Os
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.QleaSettings
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.patch.BtaoQleaPatcher
import dev.shizuka.galaxy.patch.QleaJniPatcher
import dev.shizuka.galaxy.patch.QleaProfile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.json.JSONObject

/**
 * qlea: aptX Adaptive LE (QLEA, 48 kHz Lossless 24-bit & 96 kHz HQ) over LE Audio.
 *
 * Patches five files on-device:
 * - /vendor/etc/usecaseKvManager.xml (init): 1-line fix restoring hardware IMCL (0x40a4 <-> 0x44bf)
 * - /vendor/lib64/btaudio_offload_if.so (init): QLEA V2 format/caps hook
 * - /apex/com.android.bt/etc/bluetooth/le_audio/audio_set_configurations.json (zygote)
 * - /apex/com.android.bt/etc/bluetooth/le_audio/audio_set_scenarios.json (zygote)
 * - /apex/com.android.bt/lib64/libbluetooth_jni.so (zygote, shared with AptxFeature via SharedTargetSpec)
 *
 * Also manages /data/vendor/audio_dsp/aptxble-config.cfg (the LE quality: QHS range) and sends
 * BTM_ConfigQHS (OCF 0x51: 01 00/01/02 03) whenever Bluetooth comes up.
 */
class QleaFeature(
    moduleDir: File,
    profile: DeviceProfile,
    private val adapter: () -> BluetoothAdapter?,
    private val settingsProvider: () -> QleaSettings,
    private val controllerFwEnabled: () -> Boolean,
    private val log: (String) -> Unit = {},
) : FeatureSpec, SharedTargetSpec {
    override val id = FeatureId.QLEA
    override val recipeVersion = 2
    private val halService = profile.audioHalService
    override val watches = listOf(ServiceWatch(halService), BluetoothWatch)

    private val profileFile = resolveQleaProfileFile(moduleDir, profile)
    private val qlea: QleaProfile? = runCatching { QleaProfile.parse(profileFile.readText()) }.getOrNull()
    private val gmapPropFile = File(Paths.STATE_DIR, "qlea-properties.json")

    /**
     * Picks a `qlea.json` whose `jni.stock_sha256` matches the device's actual
     * `libbluetooth_jni.so` across all bundled `profiles/` directories (so Galaxy
     * models sharing the same Bluetooth APEX match automatically), falling back to
     * the device profile's own `qlea.json`.
     */
    private fun resolveQleaProfileFile(moduleDir: File, profile: DeviceProfile): File {
        val jniSha = listOf(
            "/apex/com.android.bt/lib64/libbluetooth_jni.so",
            "/apex/com.android.btservices/lib64/libbluetooth_jni.so",
        ).firstNotNullOfOrNull { p ->
            val f = Sys.initView(p)
            if (f.isFile) runCatching { Sys.sha256(f) }.getOrNull() else null
        }
        if (jniSha != null) {
            File(moduleDir, "profiles").listFiles()?.sortedBy { it.name }?.forEach { dir ->
                val f = File(dir, "qlea.json")
                if (f.isFile) {
                    val parsed = runCatching { QleaProfile.parse(f.readText()) }.getOrNull()
                    if (parsed?.jni?.stockSha256 == jniSha) return f
                }
            }
        }
        return profile.file(moduleDir, "qlea.json")
    }

    private fun resolveBtApexPath(path: String): String = Sys.resolveBtApexPath(path)

    private fun resolveUsecaseKvPath(fallback: String): String {
        if (Sys.initView(fallback).isFile) return fallback
        val audioDir = Sys.initView("/vendor/etc/audio")
        audioDir.listFiles()?.sortedBy { it.name }?.forEach { sub ->
            if (sub.isDirectory && File(sub, "usecaseKvManager.xml").isFile) {
                return "/vendor/etc/audio/${sub.name}/usecaseKvManager.xml"
            }
        }
        return fallback
    }

    /** This device's libbluetooth_jni.so path (com.android.bt or com.android.btservices APEX). */
    private val jniPath: String? get() = qlea?.let { resolveBtApexPath(it.jni.path) }

    /** Stock SHA-256 of [jniPath] and, when it is not the profiled build, whether [QleaJniPatcher] can port the hooks to it. */
    private class JniCheck(val stockSha256: String, val error: String?, val dynamicSha256: String?)
    @Volatile private var jniCheck: JniCheck? = null

    private fun jniCheck(q: QleaProfile): JniCheck {
        val f = Sys.initView(jniPath!!)
        val bytes = f.readBytes()
        val sha = Sys.sha256(bytes)
        jniCheck?.takeIf { it.stockSha256 == sha }?.let { return it }
        val check = if (sha == q.jni.stockSha256) {
            JniCheck(sha, null, null)
        } else {
            runCatching { QleaJniPatcher.patch(bytes, q.jni) }.fold(
                { JniCheck(sha, null, Sys.sha256(it)) },
                { JniCheck(sha, it.message ?: "cannot port the QLEA hooks", null) },
            )
        }
        jniCheck = check
        return check
    }

    override val sharedTargets: Set<String> get() = jniPath?.let { setOf(it) } ?: emptySet()

    override fun layerOrder(target: String): Int = 10

    override fun sharedStockSha256(target: String): String {
        val q = qlea?.takeIf { target == jniPath } ?: throw Unsupported("not a shared target: $target")
        return jniCheck(q).stockSha256
    }

    override fun sharedNamespaces(target: String): List<String> =
        qlea?.jni?.takeIf { target == jniPath }?.namespaces ?: throw Unsupported("not a shared target: $target")

    override fun wantsSharedPatch(target: String): Boolean =
        target == jniPath && settingsProvider().priority.isAptx

    override fun ownContributionSha256(target: String): String {
        val q = qlea?.takeIf { target == jniPath } ?: throw Unsupported("not a shared target: $target")
        val c = jniCheck(q)
        return c.dynamicSha256 ?: q.jni.testedPatchedSha256 ?: q.jni.stockSha256
    }

    override fun applySharedLayer(target: String, bytes: ByteArray): ByteArray {
        val q = qlea ?: throw Unsupported("no QLEA profile for this device")
        require(target == jniPath) { "not a shared target: $target" }
        // Profiled build: the reviewed bytes. Any other build: the same hooks ported by QleaJniPatcher.
        return if (Sys.sha256(bytes) == q.jni.stockSha256) q.patchElf(q.jni, bytes, checkStockSha = false)
        else QleaJniPatcher.patch(bytes, q.jni)
    }

    override fun unsupportedReason(): String? {
        val q = qlea ?: return if (profileFile.isFile) "qlea.json is unreadable" else "no QLEA profile for this device"
        // Zygote-only targets are never mounted in init, so initView always sees stock.
        val jniPath = resolveBtApexPath(q.jni.path)
        val jniFile = Sys.initView(jniPath)
        if (!jniFile.isFile) return "$jniPath not found"
        if (Sys.mountedInInit(jniPath)) return "$jniPath is mounted in init (unmount external patch first)"
        jniCheck(q).error?.let { return "$jniPath: $it" }

        val cfgPath = resolveBtApexPath(q.configurations.path)
        val cfgFile = Sys.initView(cfgPath)
        if (!cfgFile.isFile) return "$cfgPath not found"
        if (Sys.mountedInInit(cfgPath)) return "$cfgPath is mounted in init (unmount external patch first)"
        runCatching { q.patchAudioSetConfigurations(cfgFile.readText()) }.exceptionOrNull()?.let {
            return "$cfgPath is incompatible: ${it.message}"
        }

        val scnPath = resolveBtApexPath(q.scenarios.path)
        val scnFile = Sys.initView(scnPath)
        if (!scnFile.isFile) return "$scnPath not found"
        if (Sys.mountedInInit(scnPath)) return "$scnPath is mounted in init (unmount external patch first)"
        runCatching { q.patchAudioSetScenarios(scnFile.readText(), settingsProvider().priority) }.exceptionOrNull()?.let {
            return "$scnPath is incompatible: ${it.message}"
        }

        val btao = Sys.initView(q.btao.path)
        if (!btao.isFile) return "${q.btao.path} not found"
        if (!Sys.mountedInInit(q.btao.path) && Sys.sha256(btao) != q.btao.stockSha256) {
            runCatching { BtaoQleaPatcher.analyze(btao.readBytes()) }.exceptionOrNull()?.let {
                return "${q.btao.path} cannot be analyzed: ${it.message}"
            }
        }
        val xmlPath = resolveUsecaseKvPath(q.usecaseKv.path)
        val xml = Sys.initView(xmlPath)
        if (!xml.isFile) return "$xmlPath not found"
        if (!Sys.mountedInInit(xmlPath)) {
            runCatching { q.patchUsecaseKvManager(xml.readText()) }.exceptionOrNull()?.let {
                return it.message ?: "$xmlPath does not match QLEA IMCL block"
            }
        }
        return null
    }

    override fun notReadyReason(): String? {
        if (!controllerFwEnabled()) return "turn controller_fw on first"
        Sys.bluetoothNotReady()?.let { return it }
        if (Sys.bluetoothPid() == null) return "the Bluetooth process is not running"
        if (Sys.zygotePid() == null) return "zygote64 is not running"
        return null
    }

    override fun build(outDir: File): List<FeatureMount> {
        val q = qlea ?: throw Unsupported("no QLEA profile for this device")
        val settings = settingsProvider()
        val mounts = mutableListOf<FeatureMount>()

        // 1. usecaseKvManager.xml (init) - 1-line IMCL fix
        val xmlPath = resolveUsecaseKvPath(q.usecaseKv.path)
        if (Sys.mountedInInit(xmlPath)) throw Unsupported("$xmlPath already has a mount")
        val xmlFile = Sys.initView(xmlPath)
        val xmlStockBytes = xmlFile.readBytes()
        val xmlStockSha = Sys.sha256(xmlStockBytes)
        val xmlPatched = q.patchUsecaseKvManager(String(xmlStockBytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        val xmlLabel = Sys.label(xmlFile)
        val xmlOut = writePayload(outDir, xmlPath.substringAfterLast('/'), xmlPatched, xmlLabel)
        mounts += FeatureMount(xmlPath, xmlStockSha, xmlOut.path, Sys.sha256(xmlPatched), xmlLabel, q.usecaseKv.namespaces)

        // 2. btaudio_offload_if.so (init): profiled bytes when matched, else dynamic BtaoQleaPatcher.
        if (Sys.mountedInInit(q.btao.path)) throw Unsupported("${q.btao.path} already has a mount")
        val btaoFile = Sys.initView(q.btao.path)
        val btaoStock = btaoFile.readBytes()
        val btaoStockSha = Sys.sha256(btaoStock)
        val btaoPatched = if (btaoStockSha == q.btao.stockSha256) {
            q.patchElf(q.btao, btaoStock, checkStockSha = true)
        } else {
            BtaoQleaPatcher.patch(btaoStock)
        }
        val btaoLabel = Sys.label(btaoFile)
        val btaoOut = writePayload(outDir, q.btao.path.substringAfterLast('/'), btaoPatched, btaoLabel)
        mounts += FeatureMount(q.btao.path, btaoStockSha, btaoOut.path, Sys.sha256(btaoPatched), btaoLabel, q.btao.namespaces)

        // 3. audio_set_configurations.json & 4. audio_set_scenarios.json (zygote)
        mounts += buildZygoteConfigs(outDir, q, settings)
        return mounts
    }

    override fun rebuild(outDir: File, current: List<FeatureMount>, plan: RestartPlan): List<FeatureMount> {
        val q = qlea ?: throw Unsupported("no QLEA profile for this device")
        if (plan.services.isNotEmpty()) return build(outDir)
        val initKept = current.filter { FeatureMount.INIT in it.namespaces }
        return initKept + buildZygoteConfigs(outDir, q, settingsProvider())
    }

    private fun buildZygoteConfigs(outDir: File, q: QleaProfile, settings: QleaSettings): List<FeatureMount> {
        val mounts = mutableListOf<FeatureMount>()
        val cfgPath = resolveBtApexPath(q.configurations.path)
        val cfgFile = Sys.initView(cfgPath)
        val cfgStock = cfgFile.readBytes()
        val cfgStockSha = Sys.sha256(cfgStock)
        val cfgPatched = q.patchAudioSetConfigurations(String(cfgStock, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        val cfgLabel = Sys.label(cfgFile)
        val cfgOut = writePayload(outDir, cfgPath.substringAfterLast('/'), cfgPatched, cfgLabel)
        mounts += FeatureMount(cfgPath, cfgStockSha, cfgOut.path, Sys.sha256(cfgPatched), cfgLabel, q.configurations.namespaces)

        val scnPath = resolveBtApexPath(q.scenarios.path)
        val scnFile = Sys.initView(scnPath)
        val scnStock = scnFile.readBytes()
        val scnStockSha = Sys.sha256(scnStock)
        val scnPatched = q.patchAudioSetScenarios(String(scnStock, Charsets.UTF_8), settings.priority).toByteArray(Charsets.UTF_8)
        val scnLabel = Sys.label(scnFile)
        val scnOut = writePayload(outDir, scnPath.substringAfterLast('/'), scnPatched, scnLabel)
        mounts += FeatureMount(scnPath, scnStockSha, scnOut.path, Sys.sha256(scnPatched), scnLabel, q.scenarios.namespaces)
        return mounts
    }

    override val restartPlan = RestartPlan(services = setOf(halService), bluetooth = true)

    override fun refreshRestartPlan(fromRecipeVersion: Int): RestartPlan =
        if (fromRecipeVersion == 1) RestartPlan(bluetooth = true) else restartPlan

    override fun whileBluetoothOff(on: Boolean) {
        if (on) {
            writeDspConfig(settingsProvider().quality)
            setGmapProperty()
        } else {
            removeDspConfig()
            restoreGmapProperty()
        }
    }

    /** Enables GMAP (Gaming Audio Profile) while QLEA is on, saving the earlier property value once. */
    private fun setGmapProperty() {
        val name = GMAP_PROPERTY
        if (!gmapPropFile.isFile) {
            val existed = Sys.run("getprop").text.lineSequence().any { it.startsWith("[$name]:") }
            val current = RootFiles.systemProperty(name)
            if (!existed || current != "true") {
                val saved = JSONObject()
                    .put("name", name)
                    .put("existed", existed)
                    .put("before", current)
                    .put("written", "true")
                RootFiles.writeAtomic(gmapPropFile, saved.toString(2) + "\n", 0b110_000_000)
            }
        }
        runCatching { Sys.check("setprop", name, "true") }
            .onFailure { log("qlea: could not set $name: ${it.message}") }
    }

    private fun restoreGmapProperty() {
        if (!gmapPropFile.isFile) return
        runCatching {
            val s = JSONObject(gmapPropFile.readText())
            val name = s.getString("name")
            if (RootFiles.systemProperty(name) == s.getString("written")) {
                Sys.run("setprop", name, if (s.getBoolean("existed")) s.getString("before") else "")
            }
        }
        gmapPropFile.delete()
    }

    override fun namespacesOf(target: String): List<String>? {
        val q = qlea ?: return null
        return when (target) {
            q.jni.path, resolveBtApexPath(q.jni.path) -> q.jni.namespaces
            q.btao.path -> q.btao.namespaces
            q.configurations.path, resolveBtApexPath(q.configurations.path) -> q.configurations.namespaces
            q.scenarios.path, resolveBtApexPath(q.scenarios.path) -> q.scenarios.namespaces
            q.usecaseKv.path, resolveUsecaseKvPath(q.usecaseKv.path) -> q.usecaseKv.namespaces
            else -> null
        }
    }

    enum class QhsHciResult { SENT, ALREADY_SENT, FAILED }

    @Volatile private var lastQhsSentBtPid: Int? = null

    fun resetQhsHciCache() {
        lastQhsSentBtPid = null
    }

    override fun isLive(mounts: List<FeatureMount>): Boolean {
        val hal = Sys.servicePid(halService) ?: return false
        val end = System.currentTimeMillis() + 20_000
        var bt: Int? = null
        while (System.currentTimeMillis() < end) {
            bt = Sys.bluetoothPid()?.takeIf { Sys.maps(it, "/libbluetooth_jni.so") }
            if (bt != null) break
            Thread.sleep(100)
        }
        if (bt == null) return false
        // Send QHS enable HCI before hashing large .so files so it beats LE auto-reconnect.
        adapter()?.let { a ->
            runCatching { sendQhsEnableHci(a, btPid = bt) }
                .onFailure { log("qlea: post-restart QHS HCI enable failed: ${it.message}") }
        }
        for (m in mounts) {
            val pid = if (FeatureMount.ZYGOTE in m.namespaces) bt else hal
            if (Sys.sha256(Sys.view(pid, m.target)) != m.payloadSha256) return false
        }
        val mappedOk = mounts.filter { it.target.endsWith(".so") }.all { m ->
            Sys.mapsFile(if (FeatureMount.ZYGOTE in m.namespaces) bt else hal, m.target, File(m.payload))
        }
        if (!mappedOk) return false
        if (lastQhsSentBtPid != bt) {
            adapter()?.let { a ->
                runCatching { sendQhsEnableHci(a, btPid = bt) }
                    .onFailure { log("qlea: post-restart QHS HCI enable failed: ${it.message}") }
            }
        }
        return true
    }

    /** Writes /data/vendor/audio_dsp/aptxble-config.cfg (takes effect on next CreateEncoder without BT restart). */
    fun writeDspConfig(quality: QleaQuality) {
        val q = qlea ?: return
        val dst = File(q.dspConfigPath)
        val dir = dst.parentFile ?: return
        if (!dir.isDirectory) throw IOException("${dir.path} does not exist")
        val st = Os.stat(dir.path)
        val label = Sys.label(dir)
        val tmp = File(dir, ".${dst.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(quality.configText().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Os.chown(tmp.path, st.st_uid, st.st_gid)
            Os.chmod(tmp.path, 0b110_100_100)
            RootFiles.setLabel(tmp, label)
            if (!tmp.renameTo(dst)) throw IOException("rename failed: ${dst.path}")
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    /** Rewrites /data/vendor/audio_dsp/aptxble-config.cfg only when missing or different from [quality]. */
    fun syncDspConfigIfNeeded(quality: QleaQuality) {
        val q = qlea ?: return
        val dst = File(q.dspConfigPath)
        val expected = quality.configText()
        if (dst.isFile && runCatching { dst.readText() }.getOrNull() == expected) return
        writeDspConfig(quality)
        log("qlea: synced aptxble-config.cfg to ${quality.key}")
    }

    /** Removes /data/vendor/audio_dsp/aptxble-config.cfg if Shizuka created it. */
    fun removeDspConfig() {
        val q = qlea ?: return
        val dst = File(q.dspConfigPath)
        if (dst.isFile && runCatching { dst.readText().startsWith("# shizuka") }.getOrDefault(false)) {
            dst.delete()
        }
    }

    /** Sends BTM_ConfigQHS (OCF 0x51: 01 00/01/02 03) before LE connection so QHS 5/6 is enabled. */
    fun sendQhsEnableHci(btAdapter: BluetoothAdapter, btPid: Int? = Sys.bluetoothPid(), force: Boolean = false): QhsHciResult {
        val q = qlea ?: return QhsHciResult.FAILED
        if (!btAdapter.isEnabled) return QhsHciResult.FAILED
        if (!force && btPid != null && btPid == lastQhsSentBtPid) return QhsHciResult.ALREADY_SENT
        var allOk = true
        for (cmd in q.qhsHciCommands) {
            var lastErr: Throwable? = null
            var reply: ByteArray? = null
            for (attempt in 0 until 3) {
                try {
                    reply = HciVendor.command(btAdapter, q.qhsHciOcf, cmd, 3_000L)
                    lastErr = null
                    break
                } catch (e: Throwable) {
                    lastErr = e
                    Thread.sleep(500)
                }
            }
            if (lastErr != null) {
                log("qlea: hci 0x${q.qhsHciOcf.toString(16)} ${cmd.toHex()} failed: ${lastErr.message}")
                allOk = false
            } else if (reply == null || reply.isEmpty() || reply[0].toInt() != 0) {
                log("qlea: hci 0x${q.qhsHciOcf.toString(16)} ${cmd.toHex()} status=${reply?.firstOrNull()?.toInt()?.and(0xff)}")
                allOk = false
            }
        }
        if (allOk) {
            if (btPid != null) lastQhsSentBtPid = btPid
            log("qlea: sent QHS enable HCI (fc51 01 00/01/02 03)")
            return QhsHciResult.SENT
        }
        return QhsHciResult.FAILED
    }

    companion object {
        private const val GMAP_PROPERTY = "bluetooth.profile.gmap.enabled"
    }
}
