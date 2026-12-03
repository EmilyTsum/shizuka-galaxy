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
import dev.shizuka.galaxy.patch.QleaProfile
import java.io.File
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
    private val halService = profile.audioHalService
    override val watches = listOf(ServiceWatch(halService), BluetoothWatch)

    private val profileFile = File(moduleDir, "profiles/${profile.id}/qlea.json")
    private val qlea: QleaProfile? = runCatching { QleaProfile.parse(profileFile.readText()) }.getOrNull()
    private val gmapPropFile = File(Paths.STATE_DIR, "qlea-properties.json")

    override val sharedTargets: Set<String> get() = qlea?.let { setOf(it.jni.path) } ?: emptySet()

    override fun layerOrder(target: String): Int = 10

    override fun sharedStockSha256(target: String): String =
        qlea?.jni?.takeIf { it.path == target }?.stockSha256 ?: throw Unsupported("not a shared target: $target")

    override fun sharedNamespaces(target: String): List<String> =
        qlea?.jni?.takeIf { it.path == target }?.namespaces ?: throw Unsupported("not a shared target: $target")

    override fun wantsSharedPatch(target: String): Boolean =
        qlea?.jni?.path == target && settingsProvider().priority.isAptx

    override fun ownContributionSha256(target: String): String {
        val j = qlea?.jni?.takeIf { it.path == target } ?: throw Unsupported("not a shared target: $target")
        return j.testedPatchedSha256 ?: j.stockSha256
    }

    override fun applySharedLayer(target: String, bytes: ByteArray): ByteArray {
        val q = qlea ?: throw Unsupported("no QLEA profile for this device")
        require(target == q.jni.path) { "not a shared target: $target" }
        return q.patchElf(q.jni, bytes, checkStockSha = false)
    }

    override fun unsupportedReason(): String? {
        val q = qlea ?: return if (profileFile.isFile) "qlea.json is unreadable" else "no QLEA profile for this device"
        // Zygote-only targets are never mounted in init, so initView always sees stock.
        for ((path, sha) in listOf(
            q.jni.path to q.jni.stockSha256,
            q.configurations.path to q.configurations.stockSha256,
            q.scenarios.path to q.scenarios.stockSha256,
        )) {
            val f = Sys.initView(path)
            if (!f.isFile) return "$path not found"
            if (Sys.mountedInInit(path)) return "$path is mounted in init (unmount external patch first)"
            if (Sys.sha256(f) != sha) return "$path is not the profiled build"
        }
        val btao = Sys.initView(q.btao.path)
        if (!btao.isFile) return "${q.btao.path} not found"
        if (!Sys.mountedInInit(q.btao.path) && Sys.sha256(btao) != q.btao.stockSha256) {
            return "${q.btao.path} is not the profiled build"
        }
        val xml = Sys.initView(q.usecaseKv.path)
        if (!xml.isFile) return "${q.usecaseKv.path} not found"
        if (!Sys.mountedInInit(q.usecaseKv.path)) {
            runCatching { q.patchUsecaseKvManager(xml.readText()) }.exceptionOrNull()?.let {
                return it.message ?: "${q.usecaseKv.path} does not match QLEA IMCL block"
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
        if (Sys.mountedInInit(q.usecaseKv.path)) throw Unsupported("${q.usecaseKv.path} already has a mount")
        val xmlFile = Sys.initView(q.usecaseKv.path)
        val xmlStockBytes = xmlFile.readBytes()
        val xmlStockSha = Sys.sha256(xmlStockBytes)
        val xmlPatched = q.patchUsecaseKvManager(String(xmlStockBytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        val xmlLabel = Sys.label(xmlFile)
        val xmlOut = writePayload(outDir, q.usecaseKv.path.substringAfterLast('/'), xmlPatched, xmlLabel)
        mounts += FeatureMount(q.usecaseKv.path, xmlStockSha, xmlOut.path, Sys.sha256(xmlPatched), xmlLabel, q.usecaseKv.namespaces)

        // 2. btaudio_offload_if.so (init)
        if (Sys.mountedInInit(q.btao.path)) throw Unsupported("${q.btao.path} already has a mount")
        val btaoFile = Sys.initView(q.btao.path)
        val btaoStock = btaoFile.readBytes()
        val btaoPatched = q.patchElf(q.btao, btaoStock, checkStockSha = true)
        val btaoLabel = Sys.label(btaoFile)
        val btaoOut = writePayload(outDir, q.btao.path.substringAfterLast('/'), btaoPatched, btaoLabel)
        mounts += FeatureMount(q.btao.path, q.btao.stockSha256, btaoOut.path, Sys.sha256(btaoPatched), btaoLabel, q.btao.namespaces)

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
        val cfgFile = Sys.initView(q.configurations.path)
        val cfgStock = cfgFile.readBytes()
        if (Sys.sha256(cfgStock) != q.configurations.stockSha256) throw Unsupported("${q.configurations.path} is not the profiled build")
        val cfgPatched = q.patchAudioSetConfigurations(String(cfgStock, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        val cfgLabel = Sys.label(cfgFile)
        val cfgOut = writePayload(outDir, q.configurations.path.substringAfterLast('/'), cfgPatched, cfgLabel)
        mounts += FeatureMount(q.configurations.path, q.configurations.stockSha256, cfgOut.path, Sys.sha256(cfgPatched), cfgLabel, q.configurations.namespaces)

        val scnFile = Sys.initView(q.scenarios.path)
        val scnStock = scnFile.readBytes()
        if (Sys.sha256(scnStock) != q.scenarios.stockSha256) throw Unsupported("${q.scenarios.path} is not the profiled build")
        val scnPatched = q.patchAudioSetScenarios(String(scnStock, Charsets.UTF_8), settings.priority).toByteArray(Charsets.UTF_8)
        val scnLabel = Sys.label(scnFile)
        val scnOut = writePayload(outDir, q.scenarios.path.substringAfterLast('/'), scnPatched, scnLabel)
        mounts += FeatureMount(q.scenarios.path, q.scenarios.stockSha256, scnOut.path, Sys.sha256(scnPatched), scnLabel, q.scenarios.namespaces)
        return mounts
    }

    override val restartPlan = RestartPlan(services = setOf(halService), bluetooth = true)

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
            q.jni.path -> q.jni.namespaces
            q.btao.path -> q.btao.namespaces
            q.configurations.path -> q.configurations.namespaces
            q.scenarios.path -> q.scenarios.namespaces
            q.usecaseKv.path -> q.usecaseKv.namespaces
            else -> null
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
        val mappedOk = mounts.filter { it.target.endsWith(".so") }.all { m ->
            Sys.mapsFile(if (FeatureMount.ZYGOTE in m.namespaces) bt else hal, m.target, File(m.payload))
        }
        if (!mappedOk) return false
        adapter()?.let { a ->
            runCatching { sendQhsEnableHci(a) }
                .onFailure { log("qlea: post-restart QHS HCI enable failed: ${it.message}") }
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
        tmp.writeText(quality.configText())
        Os.chown(tmp.path, st.st_uid, st.st_gid)
        Os.chmod(tmp.path, 0b110_100_100)
        RootFiles.setLabel(tmp, label)
        if (!tmp.renameTo(dst)) throw IOException("rename failed: ${dst.path}")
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
    fun sendQhsEnableHci(btAdapter: BluetoothAdapter): Boolean {
        val q = qlea ?: return false
        if (!btAdapter.isEnabled) return false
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
                log("qlea: hci 0x${q.qhsHciOcf.toString(16)} ${cmd.joinToString("") { "%02x".format(it) }} failed: ${lastErr.message}")
                allOk = false
            } else if (reply == null || reply.isEmpty() || reply[0].toInt() != 0) {
                log("qlea: hci 0x${q.qhsHciOcf.toString(16)} ${cmd.joinToString("") { "%02x".format(it) }} status=${reply?.firstOrNull()?.toInt()?.and(0xff)}")
                allOk = false
            }
        }
        if (allOk) log("qlea: sent QHS enable HCI (fc51 01 00/01/02 03)")
        return allOk
    }

    companion object {
        private const val GMAP_PROPERTY = "bluetooth.profile.gmap.enabled"
    }
}
