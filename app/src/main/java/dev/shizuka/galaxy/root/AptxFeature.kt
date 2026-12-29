// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.RootFiles
import dev.shizuka.galaxy.patch.ApkRewriter
import dev.shizuka.galaxy.patch.AppendPatcher
import dev.shizuka.galaxy.patch.AppendTarget
import dev.shizuka.galaxy.patch.AptxPort
import dev.shizuka.galaxy.patch.AptxProfile
import dev.shizuka.galaxy.patch.DexPatcher
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * aptx: turns on aptX Adaptive (ported from the old s25_aptx_adaptive module).
 * Patches libbluetooth_jni.so and Bluetooth.apk (Bluetooth app, mounted in
 * zygote64's namespace only) and the profile's Bluetooth audio session HAL
 * (Samsung SEH or AOSP AIDL, init's namespace), and sets the codec properties.
 * The APK is never in init's namespace: a zygote restarted by a soft reboot
 * would copy it, and the new system_server would take it for an update of
 * the Bluetooth app (a shared-UID system app) and reset its permissions.
 *
 * Bringing it live: Bluetooth off, restart the audio HAL, stop the Bluetooth
 * process (it is forked again from zygote64 with the mounts), Bluetooth on.
 * Like every feature, after a reboot it waits until the user applies it.
 *
 * On the profiled build the libraries get exactly the reviewed edits. Another
 * build of them (another Snapdragon Galaxy model, an OTA) gets the same patch
 * moved by [AptxPort], or the feature stays unsupported if it does not match.
 */
class AptxFeature(private val moduleDir: File, private val profile: DeviceProfile) : FeatureSpec, SharedTargetSpec {
    override val id = FeatureId.APTX
    private val halService = profile.audioHalService
    override val watches = listOf(ServiceWatch(halService), BluetoothWatch)

    @Volatile private var cachedHal: BtAudioHal.ProbeResult? = null

    private fun detectedHal(): BtAudioHal.ProbeResult {
        cachedHal?.takeIf { it.kind != BtAudioHal.Kind.UNKNOWN }?.let { return it }
        return BtAudioHal.detect().also { cachedHal = it }
    }

    private val aptxBundle: AptxBundle by lazy {
        resolveAptxBundle(
            moduleDir = moduleDir,
            profile = profile,
            detectedHal = detectedHal().kind,
            jniShaProvider = ::currentJniSha,
            halShaProvider = ::currentHalSha,
        )
    }
    private val aptxFile: File get() = aptxBundle.file
    private val aptx: AptxProfile? by lazy { runCatching { AptxProfile.parse(aptxFile.readText()) }.getOrNull() }
    private val propsFile = File(Paths.STATE_DIR, "aptx-properties.json")

    private val jniTarget get() = aptx?.targets?.firstOrNull { it.key == "jni" }

    private fun currentJniSha(): String? =
        listOf(
            "/apex/com.android.bt/lib64/libbluetooth_jni.so",
            "/apex/com.android.btservices/lib64/libbluetooth_jni.so",
        ).firstNotNullOfOrNull { p ->
            val f = Sys.initView(p)
            if (f.isFile) runCatching { Sys.sha256(f) }.getOrNull() else null
        }

    private fun currentHalSha(kind: BtAudioHal.Kind): String? {
        val path = when (kind) {
            BtAudioHal.Kind.SEH -> BtAudioHal.SEH_LIB
            BtAudioHal.Kind.AOSP -> BtAudioHal.AOSP_LIB
            else -> return null
        }
        val f = Sys.initView(path)
        return if (f.isFile) runCatching { Sys.sha256(f) }.getOrNull() else null
    }

    private fun halCompatibilityError(a: AptxProfile): String? {
        val detected = detectedHal()
        val expected = BtAudioHal.kindOfProfile(a.halKind, a.targets.firstOrNull { it.key == "hal" }?.path)
        return when {
            detected.kind == BtAudioHal.Kind.BOTH ->
                "both Samsung SEH and AOSP Bluetooth audio HAL services are registered; refusing to guess"
            detected.kind == BtAudioHal.Kind.AOSP && expected == BtAudioHal.Kind.SEH ->
                "device uses AOSP Bluetooth audio HAL (${BtAudioHal.AOSP_LIB}); this build only includes a Samsung SEH aptX payload"
            detected.kind == BtAudioHal.Kind.SEH && expected == BtAudioHal.Kind.AOSP ->
                "device uses Samsung SEH Bluetooth audio HAL (${BtAudioHal.SEH_LIB}); this build targets AOSP HAL"
            else -> null
        }
    }

    /** This device's path of [t]: libbluetooth_jni.so is in com.android.bt or com.android.btservices. */
    private fun pathOf(t: AppendTarget): String = when {
        t.key == "hal" && aptx?.halKind?.equals("aosp", ignoreCase = true) == true -> BtAudioHal.AOSP_LIB
        else -> Sys.resolveBtApexPath(t.path)
    }

    private val jniPath: String? get() = jniTarget?.let(::pathOf)

    private fun payloadOf(t: AppendTarget) = File(aptxBundle.dir, t.payload).readBytes()

    /**
     * The stock SHA-256 of a target and, when it is not the profiled build, whether
     * [AptxPort] can move the patch to it (and the SHA-256 of the result).
     */
    private class StockCheck(val stockSha256: String, val error: String?, val portedSha256: String?)
    private val checks = HashMap<String, StockCheck>()
    private var apkCheck: Pair<String, String?>? = null

    private fun checkApk(apkPath: String, editsFile: File): String? = synchronized(checks) {
        val bytes = Sys.initView(apkPath).readBytes()
        val sha = Sys.sha256(bytes)
        apkCheck?.takeIf { it.first == sha }?.let { return it.second }
        val err = runCatching {
            val edits = DexPatcher.parse(editsFile.readText())
            DexPatcher.check(ApkRewriter.read(bytes, "classes.dex"), edits)
            null
        }.getOrElse { it.message ?: "Bluetooth.apk cannot be patched" }
        apkCheck = sha to err
        return err
    }

    private fun check(t: AppendTarget, bytes: ByteArray): StockCheck = synchronized(checks) {
        val sha = Sys.sha256(bytes)
        checks[t.key]?.takeIf { it.stockSha256 == sha }?.let { return it }
        val a = aptx!!
        val c = if (sha == t.stockSha256) {
            StockCheck(sha, null, null)
        } else {
            runCatching { AptxPort.patch(bytes, payloadOf(t), t, a.metadataVa) }.fold(
                { StockCheck(sha, null, it.sha256) },
                { StockCheck(sha, it.message ?: "cannot port the aptX patch", null) },
            )
        }
        checks[t.key] = c
        return c
    }

    /** [check] of the stock file; zygote-only targets are never mounted in init, so init's view is stock. */
    private fun check(t: AppendTarget): StockCheck = check(t, Sys.initView(pathOf(t)).readBytes())

    /** [stock] patched: the reviewed edits on the profiled build, ported ones on any other. */
    private fun patchTarget(t: AppendTarget, stock: ByteArray): AppendPatcher.Result {
        val a = aptx!!
        return if (Sys.sha256(stock) == t.stockSha256) AppendPatcher.patch(stock, payloadOf(t), t, a.metadataVa)
        else AptxPort.patch(stock, payloadOf(t), t, a.metadataVa)
    }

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

    override val sharedTargets: Set<String> get() = jniPath?.let { setOf(it) } ?: emptySet()

    override fun layerOrder(target: String): Int = 20

    private fun sharedTarget(target: String): AppendTarget =
        jniTarget?.takeIf { target == jniPath } ?: throw Unsupported("not a shared target: $target")

    override fun sharedStockSha256(target: String): String = check(sharedTarget(target)).stockSha256

    override fun sharedNamespaces(target: String): List<String> = sharedTarget(target).namespaces

    override fun ownContributionSha256(target: String): String {
        val t = sharedTarget(target)
        return check(t).portedSha256 ?: t.testedPatchedSha256 ?: t.payloadSha256
    }

    override fun applySharedLayer(target: String, bytes: ByteArray): ByteArray {
        val a = aptx ?: throw Unsupported("no aptX patch for this device")
        val t = sharedTarget(target)
        // [bytes] may already carry a lower layer (QLEA), so the profiled-build test is on the stock file.
        if (check(t).stockSha256 == t.stockSha256) {
            return AppendPatcher.patch(bytes, payloadOf(t), t, a.metadataVa, checkStockSha = false).bytes
        }
        val p = AptxPort.port(bytes, payloadOf(t), t, a.metadataVa)
        return AppendPatcher.patch(bytes, p.payload, p.target, a.metadataVa, checkStockSha = false).bytes
    }

    override fun unsupportedReason(): String? {
        val a = aptx ?: return if (aptxFile.isFile) "native/aptx.json is unreadable" else "no aptX patch for this device"
        halCompatibilityError(a)?.let { return it }
        for (t in a.targets) {
            if (!File(aptxBundle.dir, t.payload).isFile) return "${t.payload} is missing from the module (${aptxBundle.id ?: "native"})"
        }
        if (!profile.file(moduleDir, a.apk.edits).isFile) return "${a.apk.edits} is missing from the module"
        for (t in a.targets) {
            val path = pathOf(t)
            if (!Sys.initView(path).isFile) return "$path not found"
            if (Sys.mountedInInit(path)) continue // ours while applied
            check(t).error?.let { return "$path: $it" }
        }
        val apkPath = bluetoothApkPath(a.apk.path)
        if (!Sys.initView(apkPath).isFile) return "$apkPath not found"
        checkApk(apkPath, profile.file(moduleDir, a.apk.edits))?.let { return "$apkPath: $it" }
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
        halCompatibilityError(a)?.let { throw Unsupported(it) }
        val zygote = Sys.zygotePid() ?: throw Unsupported("zygote64 is not running")
        val mounts = mutableListOf<FeatureMount>()
        fun stock(path: String, namespaces: List<String>): ByteArray {
            for (ns in namespaces) {
                val pid = if (ns == FeatureMount.ZYGOTE) zygote else 1
                if (Sys.mountedIn(pid, path)) throw Unsupported("$path already has a mount ($ns)")
            }
            val bytes = Sys.initView(path).readBytes()
            if (FeatureMount.ZYGOTE in namespaces && Sys.sha256(Sys.view(zygote, path)) != Sys.sha256(bytes)) {
                throw Unsupported("$path differs between init and zygote64")
            }
            return bytes
        }
        for (t in a.targets) {
            val path = pathOf(t)
            if (path in sharedTargets) continue
            val bytes = stock(path, t.namespaces)
            check(t, bytes).error?.let { throw Unsupported("$path: $it") }
            val result = patchTarget(t, bytes)
            val label = Sys.label(Sys.initView(path))
            val out = writePayload(outDir, path.substringAfterLast('/'), result.bytes, label)
            mounts += FeatureMount(path, Sys.sha256(bytes), out.path, result.sha256, label, t.namespaces)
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
        return a.targets.firstOrNull { it.path == target || pathOf(it) == target }?.namespaces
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
     * changed them since. Preserves existing saved original values if
     * [propsFile] already exists.
     */
    private fun setProperties() {
        val a = aptx ?: return
        val existing = LinkedHashMap<String, JSONObject>()
        if (propsFile.isFile) {
            runCatching {
                val arr = JSONObject(propsFile.readText()).optJSONArray("properties")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        existing[obj.getString("name")] = obj
                    }
                }
            }
        }
        val getpropLines = Sys.run("getprop").text.lines()
        val toWrite = mutableListOf<Pair<String, String>>()
        for (p in a.properties) {
            val existed = getpropLines.any { it.startsWith("[${p.name}]:") }
            val current = RootFiles.systemProperty(p.name)
            val wanted = p.wanted(current)
            if (existed && wanted == current) continue
            val prev = existing[p.name]
            if (prev != null) {
                prev.put("written", wanted)
            } else {
                existing[p.name] = JSONObject()
                    .put("name", p.name)
                    .put("existed", existed)
                    .put("before", current)
                    .put("written", wanted)
            }
            toWrite += p.name to wanted
        }
        if (existing.isNotEmpty() || toWrite.isNotEmpty()) {
            val saved = JSONArray().apply { existing.values.forEach { put(it) } }
            RootFiles.writeAtomic(propsFile, JSONObject().put("properties", saved).toString(2) + "\n", 0b110_000_000)
        }
        for ((name, wanted) in toWrite) {
            Sys.check("setprop", name, wanted)
        }
    }

    private fun restoreProperties() {
        if (!propsFile.isFile) return
        val saved = runCatching { JSONObject(propsFile.readText()).getJSONArray("properties") }.getOrNull()
        if (saved != null) {
            for (i in 0 until saved.length()) {
                val s = saved.optJSONObject(i) ?: continue
                val name = s.optString("name").takeIf { it.isNotEmpty() } ?: continue
                if (RootFiles.systemProperty(name) != s.optString("written")) continue
                Sys.run("setprop", name, if (s.optBoolean("existed")) s.optString("before") else "")
            }
        }
        propsFile.delete()
    }

    companion object {
        /** Resolved aptX payload bundle (`native/aptx/<id>/` or legacy `native/`). */
        data class AptxBundle(val id: String?, val dir: File, val file: File)

        private data class Candidate(
            val id: String,
            val dir: File,
            val file: File,
            val profile: AptxProfile,
            val halKind: BtAudioHal.Kind,
        )

        private fun isHalCompatible(bundleHal: BtAudioHal.Kind, detectedHal: BtAudioHal.Kind): Boolean = when (detectedHal) {
            BtAudioHal.Kind.SEH -> bundleHal != BtAudioHal.Kind.AOSP
            BtAudioHal.Kind.AOSP -> bundleHal != BtAudioHal.Kind.SEH
            BtAudioHal.Kind.UNKNOWN -> true
            BtAudioHal.Kind.BOTH -> false
        }

        /**
         * Selects the aptX payload bundle directory inside [moduleDir] for [profile] and [detectedHal].
         *
         * 1. Exact `native/aptx/<profile.id>/aptx.json` if bundled.
         * 2. Explicit non-generic fallback `native/aptx/<profile.fallbackId>/aptx.json` when HAL-compatible.
         * 3. For `samsung-qcom-generic`, picks among HAL-compatible bundled profiles under `native/aptx/`:
         *    - highest stock SHA-256 match score (`jni` + `hal` > `jni` > `hal`), breaking ties with
         *      [DeviceProfile.fallbackId] then lexicographical order;
         *    - otherwise [DeviceProfile.fallbackId] if HAL-compatible, else first HAL-compatible bundle.
         * 4. Legacy single-profile layout at `native/aptx.json`.
         */
        internal fun resolveAptxBundle(
            moduleDir: File,
            profile: DeviceProfile?,
            detectedHal: BtAudioHal.Kind,
            jniShaProvider: () -> String? = { null },
            halShaProvider: (BtAudioHal.Kind) -> String? = { null },
        ): AptxBundle {
            val bundlesRoot = File(moduleDir, "native/aptx")
            if (profile != null) {
                val ownDir = File(bundlesRoot, profile.id)
                val ownFile = File(ownDir, "aptx.json")
                if (ownFile.isFile) return AptxBundle(profile.id, ownDir, ownFile)
            }

            val candidates = bundlesRoot.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedBy { it.name }
                ?.mapNotNull { dir ->
                    val f = File(dir, "aptx.json")
                    if (!f.isFile) return@mapNotNull null
                    val parsed = runCatching { AptxProfile.parse(f.readText()) }.getOrNull() ?: return@mapNotNull null
                    val halKind = BtAudioHal.kindOfProfile(parsed.halKind, parsed.targets.firstOrNull { it.key == "hal" }?.path)
                    Candidate(dir.name, dir, f, parsed, halKind)
                }
                .orEmpty()

            val fallback = profile?.fallbackId?.let { fb -> candidates.firstOrNull { it.id == fb } }
            val legacyDir = File(moduleDir, "native")
            val legacy = AptxBundle(null, legacyDir, File(legacyDir, "aptx.json"))

            if (candidates.isEmpty()) return legacy

            if (profile != null && profile.id != "samsung-qcom-generic" && fallback != null && isHalCompatible(fallback.halKind, detectedHal)) {
                return AptxBundle(fallback.id, fallback.dir, fallback.file)
            }

            if (detectedHal == BtAudioHal.Kind.BOTH) {
                return fallback?.let { AptxBundle(it.id, it.dir, it.file) } ?: legacy
            }

            val compatible = candidates.filter { isHalCompatible(it.halKind, detectedHal) }
            if (compatible.isEmpty()) {
                return fallback?.let { AptxBundle(it.id, it.dir, it.file) } ?: legacy
            }

            val jniSha = jniShaProvider()
            val halShaCache = HashMap<BtAudioHal.Kind, String?>()
            fun halSha(k: BtAudioHal.Kind): String? = halShaCache.getOrPut(k) { halShaProvider(k) }

            val bestMatched = compatible
                .map { c ->
                    val jniMatch = jniSha != null && c.profile.targets.any { it.key == "jni" && it.stockSha256 == jniSha }
                    val hSha = halSha(c.halKind)
                    val halMatch = hSha != null && c.profile.targets.any { it.key == "hal" && it.stockSha256 == hSha }
                    val score = (if (jniMatch) 2 else 0) + (if (halMatch) 1 else 0)
                    c to score
                }
                .filter { it.second > 0 }
                .sortedWith(
                    compareByDescending<Pair<Candidate, Int>> { it.second }
                        .thenByDescending { it.first.id == profile?.fallbackId }
                        .thenBy { it.first.id },
                )
                .firstOrNull()
                ?.first
            if (bestMatched != null) return AptxBundle(bestMatched.id, bestMatched.dir, bestMatched.file)

            val preferred = compatible.firstOrNull { it.id == profile?.fallbackId } ?: compatible.first()
            return AptxBundle(preferred.id, preferred.dir, preferred.file)
        }
    }
}
