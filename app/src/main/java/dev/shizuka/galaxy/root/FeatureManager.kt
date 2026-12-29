// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.FeatureRecord
import dev.shizuka.galaxy.core.FeatureStore
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.Phase
import dev.shizuka.galaxy.core.Requests
import dev.shizuka.galaxy.core.Requests.fail
import dev.shizuka.galaxy.core.Requests.ok
import dev.shizuka.galaxy.core.RootFiles
import java.io.File
import java.util.Locale
import org.json.JSONObject

/**
 * Applies features (design #5-#7, #18). Owned by the helper: it is the only
 * process that mounts or restarts services.
 *
 * Enable: patch the stock files on the device, bind-mount the results in
 * their mount namespaces, restart what loads them, check the feature is live.
 * The first time a given payload is enabled on this device it runs as a
 * trial: unless confirmed (notification or `shizuka trial confirm`) it is
 * rolled back after the trial time, at once if a watched process crashes
 * twice, and by a reboot (trials are not re-applied). Confirmed features stay
 * on across reboots but are not mounted again by themselves: after a boot
 * they wait for the user's "apply" (app, notification, `shizuka apply`),
 * which mounts all of them and restarts each process once. Nothing is ever
 * mounted while the phone boots. Three crashes within two minutes turn
 * them off.
 *
 * Shared targets ([SharedTargetSpec], e.g. libbluetooth_jni.so patched by
 * both aptx and qlea) are composed from the layers of every active
 * contributor ([compose]) and mounted as one file ([install]); each
 * contributor's record holds that file under its own layer's digest.
 */
class FeatureManager(
    specs: List<FeatureSpec>,
    private val log: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Requests that are not about features (e.g. "codec"), answered by the helper. */
    private val otherRequest: (JSONObject) -> JSONObject? = { null },
    private val monoClock: () -> Long = Sys::elapsedMs,
) {
    companion object {
        const val DEFAULT_TRIAL_S = 180
        internal val OTHER_OPS = setOf(
            "codec",
            "codec_auto",
            "qlea_config",
            "qlea_restart",
            "transport_policy",
            "hci_vendor",
            "notify",
            "lock",
        )
        private const val TRIAL_CRASHES = 2
        private const val ON_CRASHES = 3
        private const val ON_CRASH_WINDOW_MS = 120_000L
        private const val BOOT_STABLE_MS = 60_000L
        private val PAYLOAD_DIR = File(Paths.STATE_DIR, "payload")
        private val SHARED_DIR = File(PAYLOAD_DIR, "shared")
        /** Left by older versions' boot-time mounting. */
        private val OLD_BOOT_FILES = listOf("boot-guard", "boot-skipped").map { File(Paths.STATE_DIR, it) }
        private const val NOT_LOADED = "the restarted processes did not load the patched files"

        /**
         * Exclusive mounts (filtered to the namespaces [plan] will restart) that must be unmounted
         * before [FeatureSpec.rebuild] so specs like [AptxFeature] see clean stock targets.
         */
        internal fun mountsToUnmountForReconfigure(
            oldExclusive: List<FeatureMount>,
            plan: RestartPlan,
        ): List<FeatureMount> {
            val unmountInit = plan.services.isNotEmpty() || plan.controller
            val unmountZygote = plan.bluetooth
            return oldExclusive.mapNotNull { m ->
                val ns = m.namespaces.filter {
                    (it == FeatureMount.INIT && unmountInit) || (it == FeatureMount.ZYGOTE && unmountZygote)
                }
                if (ns.isEmpty()) null else m.copy(namespaces = ns)
            }
        }
    }

    /** One shared target composed from its contributors' layers; [mountsByFeature] is each one's record entry. */
    private class ComposedTarget(
        val namespaces: List<String>,
        val payload: String,
        val payloadSha256: String,
        val mountsByFeature: Map<FeatureId, FeatureMount>,
    )

    private class Watched(val watch: Watch, var pid: Int, var crashes: Int?)

    private val specs = specs.associateBy { it.id }
    private val records = runCatching { FeatureStore.load() }.getOrElse {
        log("features.json unreadable, starting with no feature records: ${it.message}")
        emptyMap()
    }.toMutableMap()
    private val unsupported = mutableMapOf<FeatureId, String?>()
    private val watched = mutableMapOf<String, Watched>()
    private val crashTimes = mutableMapOf<String, MutableList<Long>>()
    private val trialCrashes = mutableMapOf<FeatureId, Int>()
    private val trialDeadlinesMono = mutableMapOf<FeatureId, Long>()
    /** ON features not mounted (after a boot): applied together when the user asks. */
    private val pendingApply = mutableSetOf<FeatureId>()
    /** ON features already mounted when the helper started, to check they are loaded. */
    private val toVerify = mutableSetOf<FeatureId>()
    private var applyNotified = false
    private val startedElapsed = monoClock()

    private fun record(id: FeatureId) = records[id] ?: FeatureRecord()

    /** QHS or controller_fw supplies the QHS-capable NVM that qlea requires. */
    private fun qhsOrControllerFwEnabled(): Boolean =
        record(FeatureId.QHS).phase != Phase.OFF || record(FeatureId.CONTROLLER_FW).phase != Phase.OFF

    private fun isMountedFeature(id: FeatureId): Boolean {
        val r = record(id)
        return r.phase != Phase.OFF && r.mounts.isNotEmpty() && r.mounts.all { isMountedPayload(it) }
    }

    /** True when an ON feature's stored mounts were built with a different recipe version than its current spec. */
    private fun isStale(id: FeatureId): Boolean {
        val spec = specs[id] ?: return false
        val r = record(id)
        return r.phase == Phase.ON && r.recipeVersion != spec.recipeVersion
    }

    /** Turns [id] off with [note] (why, or null when the user asked), retaining any [remainingMounts] that could not be unmounted. */
    private fun setOff(id: FeatureId, note: String?, remainingMounts: List<FeatureMount> = emptyList()) {
        trialDeadlinesMono.remove(id)
        records[id] = record(id).copy(phase = Phase.OFF, mounts = remainingMounts, trialDeadlineMs = 0, note = note,
            noteMs = if (note != null) clock() else 0)
    }

    /** Clears stale QHS crash notes once controller_fw supersedes QHS. */
    private fun clearSupersededQhsNote() {
        if (record(FeatureId.CONTROLLER_FW).phase == Phase.OFF) return
        val qhs = record(FeatureId.QHS)
        if (qhs.phase == Phase.OFF && qhs.note != null) {
            records[FeatureId.QHS] = qhs.copy(note = null, noteMs = 0)
        }
    }

    private fun restart(list: List<FeatureSpec>, on: Boolean) {
        if (list.isEmpty()) return
        Restarts.run(list.map { it.restartPlan }.reduce { a, b -> a + b }) { list.forEach { it.whileBluetoothOff(on) } }
    }

    private fun save() {
        FeatureStore.save(records)
        gcSharedPayloads()
    }

    /** Brings the records in line with what is actually mounted (helper start, possibly after a reboot). */
    fun reconcile() {
        Restarts.recover()
        OLD_BOOT_FILES.forEach { runCatching { it.delete() } }
        for ((id, r) in records.toMap()) {
            if (r.phase == Phase.OFF) continue
            if (r.mounts.isNotEmpty() && r.mounts.all { isMountedPayload(it) }) {
                specs[id]?.let { watchAll(it) }
                val staleNote = specs[id]?.takeIf { isStale(id) }?.let { " (stale recipe v${r.recipeVersion} -> v${it.recipeVersion})" }.orEmpty()
                log("${id.key}: ${r.phase.name.lowercase(Locale.ROOT)} and mounted$staleNote")
                if (r.phase == Phase.TRIAL) {
                    val remaining = (r.trialDeadlineMs - clock()).coerceAtLeast(0L)
                    trialDeadlinesMono[id] = monoClock() + remaining
                }
                // Mounted before this helper started (it was restarted, e.g. by an app
                // update): check what reads the files loaded them.
                if (r.phase == Phase.ON && specs[id] != null) toVerify += id
                continue
            }
            val sharedByOther = records.entries.filter { (oid, or) -> oid != id && or.phase != Phase.OFF && or.mounts.all { isMountedPayload(it) } }
                .flatMap { it.value.mounts }.map { it.target }.toSet()
            val ownMounts = r.mounts.filter { it.target !in sharedByOther }
            val partial = ownMounts.any { m -> m.namespaces.any { ns -> nsPid(ns)?.let { Sys.mountedIn(it, m.target) } == true } }
            unmountAll(ownMounts)
            if (partial) specs[id]?.let { s -> runCatching { restart(listOf(s), false) } }
            // After a reboot (or a soft reboot that dropped the zygote mounts): wait for "apply".
            if (r.phase == Phase.ON && specs[id] != null) {
                pendingApply += id
                // The mounts stay in the record: their payloads are reused when applying.
                records[id] = r.copy(note = null, noteMs = 0)
                log("${id.key}: on, waiting to be applied")
                continue
            }
            val note = if (r.phase == Phase.TRIAL) "rolled back: rebooted during the trial" else "not applied at boot"
            setOff(id, note)
            log("${id.key}: $note")
        }
        clearSupersededQhsNote()
        FeatureStore.save(records)
        refreshSupport()
    }

    private fun refreshSupport() {
        for ((id, spec) in specs) unsupported[id] = runCatching { spec.unsupportedReason() }.getOrElse { "check failed: ${it.message}" }
    }

    // --- Mounts ---

    private fun nsPid(ns: String): Int? = runCatching { Sys.namespacePid(ns) }.getOrNull()

    private fun payloadIn(pid: Int, m: FeatureMount) =
        Sys.mountedIn(pid, m.target) && runCatching { Sys.sha256(Sys.view(pid, m.target)) }.getOrNull() == m.payloadSha256

    private fun isMountedPayload(m: FeatureMount) = m.namespaces.all { ns ->
        val pid = nsPid(ns) ?: return@all false
        payloadIn(pid, m)
    }

    private fun ensurePayloadLabel(payload: String, target: String) {
        val src = File(payload)
        val want = runCatching { Sys.label(Sys.initView(target)) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        val cur = runCatching { Sys.label(src) }.getOrNull()
        if (cur != want) runCatching { RootFiles.setLabel(src, want) }
    }

    private fun bindZygiskSavedNamespaces(payload: String, target: String) {
        val saved = runCatching { MountEnv.findSavedNamespaces() }.getOrDefault(emptyList())
        for (ns in saved) {
            runCatching {
                Sys.bindInMountNs(ns.fdPath, ns.nsId, payload, target)
                log("mount: bound $target in Zygisk saved namespace ${ns.nsId} (${ns.procName}:${ns.pid})")
            }.onFailure {
                log("mount: failed to bind $target in Zygisk saved namespace ${ns.nsId}: ${it.message}")
            }
        }
    }

    private fun unmountZygiskSavedNamespaces(target: String, errors: MutableList<String>? = null) {
        val saved = runCatching { MountEnv.findSavedNamespaces() }.getOrDefault(emptyList())
        for (ns in saved) {
            runCatching {
                Sys.unmountInMountNs(ns.fdPath, ns.nsId, target)
                log("mount: unmounted $target in Zygisk saved namespace ${ns.nsId} (${ns.procName}:${ns.pid})")
            }.onFailure {
                val msg = "Zygisk saved namespace ${ns.nsId}: ${it.message}"
                errors?.add(msg)
                log("mount: failed to unmount $target in $msg")
            }
        }
    }

    private fun logMountEnvIfSuspicious(context: String) {
        val env = runCatching { MountEnv.inspect() }.getOrNull() ?: return
        if (env.umountSuspected || env.savedNamespaces.isNotEmpty()) {
            log("$context: mount env: ${env.probeSummary()}")
        }
    }

    private fun mountAll(mounts: List<FeatureMount>, onMounted: () -> Unit = {}) {
        for (m in mounts) {
            ensurePayloadLabel(m.payload, m.target)
            for (ns in m.namespaces) {
                val pid = Sys.namespacePid(ns)
                if (!payloadIn(pid, m)) {
                    Sys.bindIn(pid, m.payload, m.target)
                    onMounted()
                }
                if (ns == FeatureMount.ZYGOTE) {
                    bindZygiskSavedNamespaces(m.payload, m.target)
                }
            }
            if (!isMountedPayload(m)) throw IllegalStateException("${m.target} does not show the patched file after mounting")
        }
    }

    private fun unmountAll(mounts: List<FeatureMount>, errors: MutableList<String>? = null) {
        for (m in mounts.reversed()) for (ns in m.namespaces.reversed()) {
            val pid = nsPid(ns) ?: continue
            runCatching { Sys.unmountIn(pid, m.target) }.onFailure { errors?.add("${it.message}") }
            if (ns == FeatureMount.ZYGOTE) {
                unmountZygiskSavedNamespaces(m.target, errors)
            }
        }
    }

    /** Puts [payload] over [target] in [namespaces] (replacing another mount), or unmounts when null. */
    private fun swapMount(target: String, namespaces: List<String>, payload: String?, payloadSha: String?) {
        if (payload != null) ensurePayloadLabel(payload, target)
        for (ns in namespaces) {
            val pid = Sys.namespacePid(ns)
            if (payload == null || payloadSha == null) {
                Sys.unmountIn(pid, target)
                if (ns == FeatureMount.ZYGOTE) unmountZygiskSavedNamespaces(target)
                continue
            }
            if (Sys.mountedIn(pid, target) && runCatching { Sys.sha256(Sys.view(pid, target)) }.getOrNull() == payloadSha) continue
            Sys.unmountIn(pid, target)
            if (ns == FeatureMount.ZYGOTE) unmountZygiskSavedNamespaces(target)
            Sys.bindIn(pid, payload, target)
            if (ns == FeatureMount.ZYGOTE) bindZygiskSavedNamespaces(payload, target)
        }
    }

    private fun gcSharedPayloads() {
        if (!SHARED_DIR.isDirectory) return
        val referenced = records.values.flatMap { it.mounts }.map { it.payload }.toSet()
        SHARED_DIR.listFiles()?.forEach { f ->
            if (f.isFile && f.path !in referenced) runCatching { f.delete() }
        }
    }

    // --- Shared targets ---

    private fun sharedTargetsOf(id: FeatureId): Set<String> = (specs[id] as? SharedTargetSpec)?.sharedTargets ?: emptySet()

    private fun exclusive(id: FeatureId, mounts: List<FeatureMount>) = sharedTargetsOf(id).let { s -> mounts.filter { it.target !in s } }
    private fun shared(id: FeatureId, mounts: List<FeatureMount>) = sharedTargetsOf(id).let { s -> mounts.filter { it.target in s } }

    /** Every namespace any contributor mounts [target] in (to unmount it when nobody patches it). */
    private fun sharedNamespaces(target: String): List<String> =
        specs.values.filterIsInstance<SharedTargetSpec>().filter { target in it.sharedTargets }.flatMap { it.sharedNamespaces(target) }.distinct()

    /** Features that are on and mounted (not waiting to be applied). */
    private fun activeMountedIds(excluding: Set<FeatureId> = emptySet()): Set<FeatureId> =
        records.entries.filter { (id, r) -> id !in excluding && r.phase != Phase.OFF && id !in pendingApply }.map { it.key }.toSet()

    /**
     * Composes [target] from the layers of the features in [active] that want to
     * patch it, in ascending [SharedTargetSpec.layerOrder], and writes the result
     * under payload/shared. Null when none does.
     */
    private fun buildSharedTarget(target: String, active: Set<FeatureId>): ComposedTarget? {
        val contributors = active.mapNotNull { id ->
            val s = specs[id] as? SharedTargetSpec ?: return@mapNotNull null
            if (target !in s.sharedTargets || !s.wantsSharedPatch(target)) null else id to s
        }.sortedBy { (_, s) -> s.layerOrder(target) }
        if (contributors.isEmpty()) return null
        val stockSha = contributors.first().second.sharedStockSha256(target)
        require(contributors.all { it.second.sharedStockSha256(target) == stockSha }) { "$target: contributors disagree on stock SHA-256" }
        val namespaces = contributors.flatMap { it.second.sharedNamespaces(target) }.distinct()
        val stockFile = Sys.initView(target)
        if (!stockFile.isFile) throw Unsupported("$target not found")
        if (FeatureMount.INIT in namespaces && Sys.mountedInInit(target)) throw Unsupported("$target cannot be shared while mounted in init")
        val stockBytes = stockFile.readBytes()
        val actualSha = Sys.sha256(stockBytes)
        if (actualSha != stockSha) throw Unsupported("$target ${actualSha.take(16)}… is not the profiled build")
        val bytes = contributors.fold(stockBytes) { cur, (_, s) -> s.applySharedLayer(target, cur) }
        val label = Sys.label(stockFile)
        val sha = Sys.sha256(bytes)
        val base = target.substringAfterLast('/')
        val dot = base.lastIndexOf('.')
        val name = if (dot > 0) "${base.substring(0, dot)}.${sha.take(16)}${base.substring(dot)}" else "$base.${sha.take(16)}"
        val out = File(SHARED_DIR, name)
        if (!out.isFile || runCatching { Sys.sha256(out) }.getOrNull() != sha) writePayload(SHARED_DIR, name, bytes, label)
        val mountsByFeature = contributors.associate { (id, s) ->
            id to FeatureMount(target, stockSha, out.path, sha, label, namespaces, ownSha256 = s.ownContributionSha256(target))
        }
        return ComposedTarget(namespaces, out.path, sha, mountsByFeature)
    }

    /** [buildSharedTarget] for each of [targets]; throws if any cannot be built. */
    private fun compose(targets: Collection<String>, active: Set<FeatureId>) = targets.associateWith { buildSharedTarget(it, active) }

    /**
     * Mounts each composed target (stock where nobody patches it) and records
     * each contributor in [active] with its new entry. Failures go to [errors],
     * or are thrown without it.
     */
    private fun install(
        composed: Map<String, ComposedTarget?>,
        active: Set<FeatureId>,
        errors: MutableList<String>? = null,
        onMounted: () -> Unit = {},
    ) {
        for ((t, c) in composed) {
            try {
                swapMount(t, c?.namespaces ?: sharedNamespaces(t), c?.payload, c?.payloadSha256)
                onMounted()
                for (oid in active) if (t in sharedTargetsOf(oid)) {
                    val kept = record(oid).mounts.filter { it.target != t }
                    records[oid] = record(oid).copy(mounts = kept + listOfNotNull(c?.mountsByFeature?.get(oid)))
                }
            } catch (e: Exception) {
                errors?.add("$t: ${e.message}") ?: throw e
            }
        }
    }

    /** Best effort: composes and installs [targets] for [active]; a target that cannot be built goes back to stock. */
    private fun resync(targets: Collection<String>, active: Set<FeatureId>, errors: MutableList<String> = mutableListOf()) {
        for (t in targets) {
            val c = runCatching { buildSharedTarget(t, active) }.onFailure { errors += "$t: ${it.message}" }.getOrNull()
            install(mapOf(t to c), active, errors)
        }
        if (errors.isNotEmpty()) log("shared targets: ${errors.joinToString("; ")}")
    }

    /** True when [id] is ON or TRIAL and mounted. */
    fun isFeatureActive(id: FeatureId): Boolean = record(id).phase != Phase.OFF && id !in pendingApply

    /** True when [id] is ON or TRIAL (including pending post-reboot apply). */
    fun isFeatureEnabled(id: FeatureId): Boolean = record(id).phase != Phase.OFF

    // --- Watching ---

    private fun watchAll(spec: FeatureSpec) {
        for (w in spec.watches) {
            val pid = w.pid() ?: continue
            watched[w.name] = Watched(w, pid, if (w.countsCrashes) w.crashCount() else null)
        }
    }

    fun tick() {
        val nowMono = monoClock()
        checkCrashes(nowMono)
        for ((id, r) in records.toMap()) {
            if (r.phase == Phase.TRIAL) {
                val monoDeadline = trialDeadlinesMono.getOrPut(id) {
                    nowMono + (r.trialDeadlineMs - clock()).coerceAtLeast(0L)
                }
                if (nowMono >= monoDeadline) disable(id, "rolled back: the trial was not confirmed in time")
            }
        }
        verifyMounted()
        notifyPending()
        for ((reqId, body) in Requests.take()) {
            val answer = runCatching { handle(body ?: JSONObject()) }.getOrElse { fail(it.message ?: it.toString()) }
            Requests.answer(reqId, answer)
        }
    }

    private fun notReady(spec: FeatureSpec): String? = runCatching { spec.notReadyReason() }.getOrElse { it.message }

    /** Features mounted before the helper started: loaded, or waiting to be applied (restart only). */
    private fun verifyMounted() {
        val id = toVerify.firstOrNull() ?: return
        val spec = specs[id] ?: run { toVerify.remove(id); return }
        if (notReady(spec) != null) return
        toVerify.remove(id)
        val r = record(id)
        if (r.phase != Phase.ON) return
        if (runCatching { spec.isLive(r.mounts) }.getOrDefault(false)) {
            log("${id.key}: mounted and loaded")
            return
        }
        pendingApply += id
        log("${id.key}: mounted but not loaded; waiting to be applied")
    }

    /** One notification while features wait to be applied, once Bluetooth is up; cleared when none wait. */
    private fun notifyPending() {
        val waiting = pendingApply.filter { record(it).phase == Phase.ON }
        if (waiting.isEmpty()) {
            if (applyNotified) { runCatching { AppBridge.applyCleared() }; applyNotified = false }
            return
        }
        if (applyNotified) return
        if (waiting.any { id -> specs[id]?.let { notReady(it) } != null }) return
        runCatching { AppBridge.applyAvailable(waiting.sorted().map { it.key }) }
            .onFailure { log("apply notification failed: ${it.message}") }
        applyNotified = true
    }

    private fun checkCrashes(nowMono: Long) {
        for ((name, w) in watched.toMap()) {
            val pid = w.watch.pid() ?: continue
            if (pid == w.pid) continue
            val count = if (w.watch.countsCrashes) w.watch.crashCount() else null
            val crashed = if (!w.watch.countsCrashes) true else count != null && w.crashes != null && count > w.crashes!!
            // Services restart on their own while the system comes up (a soft
            // reboot restarts the audio HAL): suppress ON crashes during boot, never TRIAL.
            val booting = nowMono - startedElapsed < BOOT_STABLE_MS
            val hasTrial = records.any { (id, r) -> r.phase == Phase.TRIAL && specs[id]?.watches?.any { it.name == name } == true }
            val note = when {
                !crashed -> ""
                !booting -> ", counted as a crash"
                hasTrial -> ", during boot (counted for trial)"
                else -> ", during boot, not counted"
            }
            log("$name restarted (${w.pid} -> $pid)$note")
            w.pid = pid
            w.crashes = count
            if (!crashed) continue
            val times = if (!booting) {
                crashTimes.getOrPut(name) { mutableListOf() }.also { t ->
                    t += nowMono
                    t.removeAll { nowMono - it > ON_CRASH_WINDOW_MS }
                }
            } else null
            for (id in records.keys.toList()) {
                val r = record(id)
                if (r.phase == Phase.OFF) continue
                if (specs[id]?.watches?.any { it.name == name } != true) continue
                when (r.phase) {
                    Phase.TRIAL -> {
                        val n = (trialCrashes[id] ?: 0) + 1
                        trialCrashes[id] = n
                        if (n >= TRIAL_CRASHES) disable(id, "rolled back: $name crashed $n times during the trial")
                    }
                    Phase.ON -> if (!booting && (times?.size ?: 0) >= ON_CRASHES) {
                        disable(id, "turned off: $name crashed ${times!!.size} times within two minutes")
                    }
                    Phase.OFF -> {}
                }
            }
        }
    }

    // --- Requests ---

    fun handle(req: JSONObject): JSONObject {
        val op = req.optString("op")
        if (op in OTHER_OPS) {
            return otherRequest(req) ?: fail("$op is not available")
        }
        if (op == "apply") {
            val ids = pendingApply.toList()
            val r = applyPending(ids)
            if (ids.isNotEmpty()) runCatching { AppBridge.applyResult(r.optBoolean("ok"), r.optString("message")) }
            return r
        }
        if (op == "refresh") {
            val raw = req.optString("feature").trim()
            val target = if (raw.isEmpty()) null else FeatureId.parse(raw) ?: return fail("unknown feature '$raw'")
            return refresh(target, req.optBoolean("force", false))
        }
        val id = FeatureId.parse(req.optString("feature")) ?: return fail("unknown feature '${req.optString("feature")}'")
        val phase = record(id).phase
        return when (op) {
            "enable" -> enable(id, req.optInt("trial_seconds", DEFAULT_TRIAL_S))
            "disable" -> if (phase == Phase.OFF) ok("${id.key} is already off") else disable(id, null)
            "confirm" -> confirm(id)
            "rollback" -> if (phase != Phase.TRIAL) fail("${id.key} is not in a trial") else disable(id, null, "rolled back")
            else -> fail("unknown operation '$op'")
        }
    }

    fun enable(id: FeatureId, trialSeconds: Int): JSONObject {
        val r = record(id)
        if (id in pendingApply) return applyPending(listOf(id))
        if (r.phase != Phase.OFF) return ok("${id.key} is already ${r.phase.name.lowercase(Locale.ROOT)}")
        val spec = specs[id] ?: return fail("${id.key} is not available on this device")
        if (trialSeconds !in 60..900) return fail("trial time must be 60..900 seconds")
        return apply(id, spec, trialSeconds)
    }

    /** Payloads from an earlier apply that still fit the current stock files, mount namespaces, and recipe version. */
    private fun reusable(spec: FeatureSpec, mounts: List<FeatureMount>, recipeVersion: Int): Boolean =
        recipeVersion == spec.recipeVersion && mounts.isNotEmpty() && mounts.all { m ->
            val f = File(m.payload)
            f.isFile && (spec.namespacesOf(m.target)?.let { it == m.namespaces } ?: true) && runCatching {
                Sys.sha256(f) == m.payloadSha256 && (payloadIn(1, m) || Sys.sha256(Sys.initView(m.target)) == m.stockSha256)
            }.getOrDefault(false)
        }

    /** The feature's own (not shared) payloads: [previous] ones if still mounted or usable, else built anew. */
    private fun exclusivePayloads(
        id: FeatureId,
        spec: FeatureSpec,
        previous: List<FeatureMount>,
        recipeVersion: Int = spec.recipeVersion,
    ): Pair<List<FeatureMount>, Boolean> {
        val reuse = exclusive(id, previous)
        val mounted = recipeVersion == spec.recipeVersion && reuse.isNotEmpty() && reuse.all { isMountedPayload(it) }
        return when {
            mounted -> reuse to true
            reusable(spec, reuse, recipeVersion) -> reuse to false
            else -> spec.build(File(PAYLOAD_DIR, id.key)) to false
        }
    }

    private fun apply(id: FeatureId, spec: FeatureSpec, trialSeconds: Int): JSONObject {
        spec.unsupportedReason()?.let { return failOff(id, "${id.key} is not supported: $it") }
        if (id == FeatureId.QLEA && !(isMountedFeature(FeatureId.QHS) || isMountedFeature(FeatureId.CONTROLLER_FW))) {
            return failOff(id, "${id.key} cannot be applied now: turn QHS or controller_fw on first")
        }
        spec.notReadyReason()?.let { return failOff(id, "${id.key} cannot be applied now: $it") }
        val sharedTargets = sharedTargetsOf(id)
        val activeBefore = activeMountedIds(excluding = setOf(id))
        val activeAfter = activeBefore + id
        val built = try {
            exclusivePayloads(id, spec, emptyList()) to compose(sharedTargets, activeAfter)
        } catch (e: Unsupported) {
            return failOff(id, "${id.key} is not supported: ${e.message}")
        } catch (e: Exception) {
            return failOff(id, "${id.key} could not be patched: ${e.message}")
        }
        val (exclusiveMounts, alreadyMounted) = built.first
        val composed = built.second
        // Two features never mount over the same exclusive file (qhs and controller_fw both replace the NVM).
        records.entries.firstOrNull { (other, o) ->
            other != id && o.phase != Phase.OFF && o.mounts.any { om -> exclusiveMounts.any { it.target == om.target } }
        }?.let { (other, _) -> return failOff(id, "${id.key} cannot be applied while ${other.key} is on: turn ${other.key} off first") }
        val mounts = exclusiveMounts + composed.values.mapNotNull { it?.mountsByFeature?.get(id) }
        // Other features whose shared files now carry this one's layer too.
        val coActive = activeBefore.filter { o -> sharedTargetsOf(o).any { it in sharedTargets } }
        var mountedAny = false
        var restarted = false
        try {
            if (!alreadyMounted) mountAll(exclusiveMounts) { mountedAny = true }
            install(composed, activeAfter) { mountedAny = true }
            restarted = true
            restart(listOf(spec), true)
            if (!spec.isLive(mounts)) {
                logMountEnvIfSuspicious("${id.key} enable")
                throw IllegalStateException(NOT_LOADED)
            }
            for (o in coActive) {
                if (specs[o]?.isLive(record(o).mounts) == false) {
                    logMountEnvIfSuspicious("${o.key} shared enable")
                    throw IllegalStateException("${o.key} did not load the shared patched file")
                }
            }
            watchAll(spec)
        } catch (e: Exception) {
            unmountAll(exclusiveMounts)
            val stillMounted = exclusiveMounts.filter { runCatching { isMountedPayload(it) }.getOrDefault(false) }
            resync(sharedTargets, activeBefore)
            if (restarted) {
                runCatching { restart(listOf(spec), false) }
                runCatching { watchAll(spec) }
            } else if (mountedAny) {
                runCatching { Restarts.run(spec.restartPlan) {} }
            }
            setOff(id, "failed to apply: ${e.message}", stillMounted)
            save()
            log("${id.key}: failed to apply: ${e.message}")
            return fail("${id.key} could not be applied and was reverted: ${e.message}")
        }
        val digest = FeatureRecord.digestOf(mounts)
        val trial = digest !in record(id).confirmed
        val deadline = if (trial) clock() + trialSeconds * 1000L else 0L
        if (trial) trialDeadlinesMono[id] = monoClock() + trialSeconds * 1000L else trialDeadlinesMono.remove(id)
        records[id] = record(id).copy(phase = if (trial) Phase.TRIAL else Phase.ON, mounts = mounts, trialDeadlineMs = deadline,
            note = null, noteMs = 0, recipeVersion = spec.recipeVersion)
        trialCrashes.remove(id)
        if (id == FeatureId.CONTROLLER_FW) clearSupersededQhsNote()
        save()
        refreshSupport()
        log("${id.key}: applied (${if (trial) "trial ${trialSeconds}s" else "confirmed before"}), payload ${digest.take(16)}")
        if (trial) runCatching { AppBridge.trialStarted(id.key, deadline) }
        return ok(if (trial) "${id.key} applied as a trial; confirm within $trialSeconds s (shizuka trial confirm)" else "${id.key} applied")
    }

    /**
     * Rebuilds and swaps mounts for an already-active feature whose runtime settings changed
     * (e.g. QLEA codec priority 48k / 96k / LC3), keeping its phase without triggering a new trial.
     */
    fun reconfigure(id: FeatureId, planOverride: RestartPlan? = null): JSONObject {
        val r = record(id)
        if (r.phase == Phase.OFF || id in pendingApply) return ok("${id.key} settings saved (will apply when enabled)")
        val spec = specs[id] ?: return fail("${id.key} is not available on this device")
        spec.notReadyReason()?.let { return fail("${id.key} cannot be reconfigured now: $it") }
        val plan = planOverride ?: spec.restartPlan
        val sharedTargets = sharedTargetsOf(id)
        val oldExclusive = exclusive(id, r.mounts)
        val active = activeMountedIds()
        val rollbackDir = File(PAYLOAD_DIR, "${id.key}.rollback")
        rollbackDir.deleteRecursively()
        val backedUp = mutableListOf<Pair<File, File>>()
        for (m in oldExclusive) {
            val src = File(m.payload)
            if (src.isFile) {
                rollbackDir.mkdirs()
                val dst = File(rollbackDir, src.name)
                runCatching { src.copyTo(dst, overwrite = true) }.onSuccess { backedUp += src to dst }
            }
        }
        fun restoreExclusiveBackups() {
            for ((orig, bak) in backedUp) {
                runCatching {
                    val label = runCatching { Sys.label(orig) }.getOrNull()
                    bak.copyTo(orig, overwrite = true)
                    if (label != null) RootFiles.setLabel(orig, label)
                }
            }
        }
        val newExclusive: List<FeatureMount>
        val composed: Map<String, ComposedTarget?>
        try {
            // Unmount namespaces that [plan] will restart so specs (e.g. aptx Bluetooth.apk in zygote) see stock files.
            unmountAll(mountsToUnmountForReconfigure(oldExclusive, plan))
            newExclusive = spec.rebuild(File(PAYLOAD_DIR, id.key), oldExclusive, plan)
            composed = compose(sharedTargets, active)
        } catch (e: Exception) {
            restoreExclusiveBackups()
            rollbackDir.deleteRecursively()
            runCatching { mountAll(oldExclusive) }
            return fail("${id.key} reconfigure failed: ${e.message}")
        }
        val coActive = active.filter { it != id && sharedTargetsOf(it).any { t -> t in sharedTargets } }
        val recordSnapshot = (listOf(id) + coActive).associateWith { record(it) }
        try {
            unmountAll(oldExclusive.filter { old -> newExclusive.none { it.target == old.target } })
            for (m in newExclusive) swapMount(m.target, m.namespaces, m.payload, m.payloadSha256)
            install(composed, active)
            Restarts.run(plan) { spec.whileBluetoothOff(true) }
            if (!spec.isLive(newExclusive + shared(id, record(id).mounts))) {
                logMountEnvIfSuspicious("${id.key} reconfigure")
                throw IllegalStateException("the restarted processes did not load the updated files")
            }
            watchAll(spec)
        } catch (e: Exception) {
            unmountAll(newExclusive.filter { n -> oldExclusive.none { it.target == n.target } })
            restoreExclusiveBackups()
            for (m in oldExclusive) runCatching { swapMount(m.target, m.namespaces, m.payload, m.payloadSha256) }
            for ((fid, rec) in recordSnapshot) records[fid] = rec
            resync(sharedTargets, active)
            runCatching { Restarts.run(plan) { spec.whileBluetoothOff(true) } }
            runCatching { watchAll(spec) }
            save()
            log("${id.key}: reconfigure failed: ${e.message}")
            return fail("${id.key} reconfigure failed: ${e.message}")
        } finally {
            rollbackDir.deleteRecursively()
        }
        val newMounts = newExclusive + shared(id, record(id).mounts)
        val digest = FeatureRecord.digestOf(newMounts)
        // A confirmed feature stays confirmed with its new settings.
        records[id] = record(id).copy(mounts = newMounts, confirmed = if (r.phase == Phase.ON) r.confirmed + digest else r.confirmed,
            recipeVersion = spec.recipeVersion)
        save()
        log("${id.key}: reconfigured, payload ${digest.take(16)}")
        return ok("${id.key} updated")
    }

    /**
     * Rebuilds and swaps mounts for stale (or forced) ON features so APK recipe updates take effect
     * without touching unchanged features.
     */
    fun refresh(id: FeatureId? = null, force: Boolean = false): JSONObject {
        if (id != null) {
            val r = record(id)
            if (r.phase == Phase.OFF) return ok("${id.key} is off")
            if (id in pendingApply) return applyPending(listOf(id))
            if (r.phase != Phase.ON) return fail("${id.key} is in a trial; confirm or roll back first")
            val spec = specs[id] ?: return fail("${id.key} is not available on this device")
            if (!force && !isStale(id)) return ok("${id.key} is already up to date")
            return reconfigure(id, spec.refreshRestartPlan(r.recipeVersion))
        }
        val targets = FeatureId.entries.filter { fid ->
            val r = record(fid)
            r.phase == Phase.ON && specs.containsKey(fid) && (force || isStale(fid))
        }
        if (targets.isEmpty()) return ok("all features are up to date")
        val updated = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (fid in targets) {
            val res = refresh(fid, force)
            if (res.optBoolean("ok")) updated += fid.key else failed += "${fid.key} (${res.optString("message")})"
        }
        val message = listOfNotNull(
            updated.takeIf { it.isNotEmpty() }?.let { "refreshed: ${it.joinToString()}" },
            failed.takeIf { it.isNotEmpty() }?.let { "failed: ${it.joinToString()}" },
        ).joinToString("; ")
        return Requests.reply(failed.isEmpty(), message)
    }

    /**
     * Applies confirmed features that are on but not mounted (after a boot),
     * together: every payload mounted, then one restart of what any of them
     * needs. A feature that fails is unmounted and turned off; the rest stay.
     */
    fun applyPending(ids: List<FeatureId>): JSONObject {
        if (ids.isEmpty()) return ok("nothing to apply")
        val failed = mutableListOf<String>()
        fun drop(id: FeatureId, why: String) {
            pendingApply.remove(id)
            failOff(id, "${id.key} could not be applied: $why")
            failed += "${id.key} ($why)"
        }
        val built = mutableMapOf<FeatureId, List<FeatureMount>>()
        for (id in ids.sorted()) {
            val spec = specs[id] ?: continue
            val unsupportedReason = runCatching { spec.unsupportedReason() }.getOrElse { it.message }
            val notReadyReason = notReady(spec)
            when {
                unsupportedReason != null -> drop(id, "not supported: $unsupportedReason")
                // Not ready (e.g. Bluetooth off): stays waiting.
                notReadyReason != null -> failed += "${id.key} ($notReadyReason)"
                else -> runCatching {
                    val r = record(id)
                    built[id] = exclusivePayloads(id, spec, r.mounts, r.recipeVersion).first
                }.onFailure { drop(id, "${it.message}") }
            }
        }
        val activeBefore = activeMountedIds()
        val touched = built.keys.flatMap { sharedTargetsOf(it) }.toMutableSet()
        // What each feature's shared files will be, to check against what the user confirmed.
        val preview = touched.associateWith { t ->
            runCatching { buildSharedTarget(t, activeBefore + built.keys) }.onFailure { log("shared target $t build failed: ${it.message}") }.getOrNull()
        }
        val mounted = mutableListOf<FeatureId>()
        val upgrading = mutableSetOf<FeatureId>()
        for ((id, ex) in built) {
            val full = ex + sharedTargetsOf(id).mapNotNull { preview[it]?.mountsByFeature?.get(id) }
            try {
                val isUpgrade = isStale(id)
                if (!isUpgrade && FeatureRecord.digestOf(full) !in record(id).confirmed) {
                    throw Unsupported("the patched files changed since they were confirmed; turn it off and on again")
                }
                if (isUpgrade) upgrading += id
                mountAll(ex)
                mounted += id
            } catch (e: Exception) {
                runCatching { unmountAll(ex) }
                drop(id, "${e.message}")
            }
        }
        // QLEA requires qhs or controller_fw: it must be successfully mounted in this apply
        // (or already mounted); merely being ON and pending after a reboot is not enough.
        fun dependencyAvailable(id: FeatureId): Boolean = id in mounted || isMountedFeature(id)
        if (!(dependencyAvailable(FeatureId.QHS) || dependencyAvailable(FeatureId.CONTROLLER_FW))) {
            val depStillOn = qhsOrControllerFwEnabled()
            val qleaTouched = FeatureId.QLEA in built || FeatureId.QLEA in pendingApply || FeatureId.QLEA in ids
            if (qleaTouched) {
                if (depStillOn) {
                    // Dependency is ON but not ready yet (e.g. Bluetooth off): keep QLEA pending.
                    if (mounted.remove(FeatureId.QLEA)) {
                        built[FeatureId.QLEA]?.let { runCatching { unmountAll(it) } }
                    }
                    pendingApply.add(FeatureId.QLEA)
                } else {
                    if (mounted.remove(FeatureId.QLEA)) {
                        built[FeatureId.QLEA]?.let { runCatching { unmountAll(it) } }
                    }
                    drop(FeatureId.QLEA, "qhs/controller_fw failed to apply")
                }
            }
        }
        // Recompose for exactly the features that passed, then restart once for all of them.
        mounted.forEach { pendingApply.remove(it) }
        resync(touched, activeBefore + mounted)
        val mountedSpecs = mounted.mapNotNull { specs[it] }
        val restartError = runCatching { restart(mountedSpecs, true) }.exceptionOrNull()
        val applied = mutableListOf<String>()
        val revert = mutableListOf<FeatureSpec>()
        for (id in mounted) {
            val spec = specs.getValue(id)
            val mounts = built.getValue(id) + shared(id, record(id).mounts)
            if (restartError == null && runCatching { spec.isLive(mounts) }.getOrDefault(false)) {
                val r = record(id)
                val confirmed = if (id in upgrading) r.confirmed + FeatureRecord.digestOf(mounts) else r.confirmed
                records[id] = r.copy(mounts = mounts, confirmed = confirmed, note = null, noteMs = 0, recipeVersion = spec.recipeVersion)
                applied += id.key
            } else {
                if (restartError == null) logMountEnvIfSuspicious("${id.key} apply")
                unmountAll(built.getValue(id))
                val stillMounted = built.getValue(id).filter { runCatching { isMountedPayload(it) }.getOrDefault(false) }
                revert += spec
                val why = restartError?.message ?: NOT_LOADED
                setOff(id, "failed to apply: $why", stillMounted)
                failed += "${id.key} ($why)"
            }
        }
        // If both qhs and controller_fw failed post-restart and were turned off, revert QLEA before resync/restart.
        if (!qhsOrControllerFwEnabled() && isFeatureEnabled(FeatureId.QLEA)) {
            val qleaMounts = built[FeatureId.QLEA] ?: exclusive(FeatureId.QLEA, record(FeatureId.QLEA).mounts)
            runCatching { unmountAll(qleaMounts) }
            specs[FeatureId.QLEA]?.let { if (it !in revert) revert += it }
            applied.remove(FeatureId.QLEA.key)
            pendingApply.remove(FeatureId.QLEA)
            touched += sharedTargetsOf(FeatureId.QLEA)
            setOff(FeatureId.QLEA, "failed to apply: qhs/controller_fw failed to apply")
            failed += "${FeatureId.QLEA.key} (qhs/controller_fw failed to apply)"
        }
        if (revert.isNotEmpty()) resync(touched, activeMountedIds())
        runCatching { restart(revert, false) }
        mountedSpecs.forEach { runCatching { watchAll(it) } }
        clearSupersededQhsNote()
        save()
        refreshSupport()
        val message = listOfNotNull(
            applied.takeIf { it.isNotEmpty() }?.let { "applied: ${it.joinToString()}" },
            failed.takeIf { it.isNotEmpty() }?.let { "not applied: ${it.joinToString()}" },
        ).joinToString("; ")
        log("apply: $message")
        return Requests.reply(failed.isEmpty(), message)
    }

    private fun failOff(id: FeatureId, message: String): JSONObject {
        val r = record(id)
        if (r.phase != Phase.OFF || r.note != message) {
            setOff(id, message)
            FeatureStore.save(records)
        }
        log(message)
        return fail(message)
    }

    fun confirm(id: FeatureId): JSONObject {
        val r = record(id)
        if (r.phase != Phase.TRIAL) return fail("${id.key} is not in a trial")
        trialDeadlinesMono.remove(id)
        records[id] = r.copy(phase = Phase.ON, confirmed = r.confirmed + r.digest, trialDeadlineMs = 0, note = null, noteMs = 0)
        FeatureStore.save(records)
        log("${id.key}: confirmed, payload ${r.digest.take(16)}")
        runCatching { AppBridge.trialEnded(id.key, "confirmed", null) }
        return ok("${id.key} confirmed; it stays on after reboots")
    }

    /**
     * Unmounts [id] and restarts what loaded it. [note] says why when it was not
     * the user's choice; [done] is the user-facing verb ("turned off").
     */
    fun disable(id: FeatureId, note: String?, done: String = "turned off"): JSONObject {
        if (id == FeatureId.CONTROLLER_FW && isFeatureEnabled(FeatureId.QLEA) &&
            record(FeatureId.QHS).phase == Phase.OFF) {
            if (note == null) {
                return fail("controller_fw cannot be turned off while qlea is on: turn qlea off first")
            }
            disable(FeatureId.QLEA, "turned off: controller_fw was disabled")
        }
        if (id == FeatureId.QHS && isFeatureEnabled(FeatureId.QLEA) &&
            record(FeatureId.CONTROLLER_FW).phase == Phase.OFF) {
            if (note == null) {
                return fail("qhs cannot be turned off while qlea is on: turn qlea off first")
            }
            disable(FeatureId.QLEA, "turned off: qhs was disabled")
        }
        val r = record(id)
        val spec = specs[id]
        val exclusiveMounts = exclusive(id, r.mounts)
        val sharedMounts = shared(id, r.mounts)
        val mounted = r.mounts.any { m -> m.namespaces.any { ns -> nsPid(ns)?.let { Sys.mountedIn(it, m.target) } == true } }
        pendingApply.remove(id)
        toVerify.remove(id)
        val errors = mutableListOf<String>()
        unmountAll(exclusiveMounts, errors)
        val stillMounted = exclusiveMounts.filter { m ->
            m.namespaces.any { ns -> nsPid(ns)?.let { Sys.mountedIn(it, m.target) } == true }
        }
        setOff(id, note, stillMounted)
        val remaining = activeMountedIds()
        resync(sharedMounts.map { it.target }, remaining, errors)
        // Not mounted (waiting to be applied): nothing to restart.
        if (spec != null && mounted) {
            runCatching { restart(listOf(spec), false) }.onFailure { errors += "${it.message}" }
            runCatching { watchAll(spec) }
        }
        fun check(m: FeatureMount, expected: String) = m.namespaces.forEach { ns ->
            val pid = nsPid(ns) ?: return@forEach
            val sha = runCatching { Sys.sha256(Sys.view(pid, m.target)) }.getOrNull()
            if (sha != expected) errors += "${m.target} is not as expected in $ns (${sha?.take(16)})"
        }
        exclusiveMounts.forEach { check(it, it.stockSha256) }
        sharedMounts.forEach { m ->
            // The file the remaining contributors share, or stock.
            check(m, remaining.firstNotNullOfOrNull { o -> record(o).mounts.firstOrNull { it.target == m.target }?.payloadSha256 } ?: m.stockSha256)
        }
        if (errors.isNotEmpty()) {
            val retained = exclusiveMounts.filter { m ->
                m.namespaces.any { ns -> nsPid(ns)?.let { Sys.mountedIn(it, m.target) } == true }
            }
            setOff(id, listOfNotNull(note, "problems: ${errors.joinToString("; ")}").joinToString("; "), retained)
        }
        trialCrashes.remove(id)
        save()
        refreshSupport()
        val summary = record(id).note ?: done
        log("${id.key}: $summary")
        if (r.phase == Phase.TRIAL) runCatching { AppBridge.trialEnded(id.key, "rolled_back", record(id).note) }
        return Requests.reply(errors.isEmpty(), "${id.key} ${if (errors.isEmpty() && note == null) done else summary}")
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        val nowWall = clock()
        val nowMono = monoClock()
        for (id in FeatureId.entries) {
            val r = record(id)
            val remainingS = if (r.phase == Phase.TRIAL) {
                val remMs = trialDeadlinesMono[id]?.let { it - nowMono } ?: (r.trialDeadlineMs - nowWall)
                remMs.coerceAtLeast(0L) / 1000L
            } else null
            put(id.key, JSONObject()
                .put("phase", r.phase.name.lowercase(Locale.ROOT))
                .put("available", specs.containsKey(id) && (unsupported[id] == null || r.phase != Phase.OFF))
                .put("unsupported_reason", if (specs.containsKey(id)) unsupported[id] ?: JSONObject.NULL else "not available for this device")
                .put("trial_remaining_s", remainingS ?: JSONObject.NULL)
                .put("payload", if (r.phase == Phase.OFF) JSONObject.NULL else r.digest.take(16))
                .put("pending_apply", id in pendingApply)
                .put("stale", isStale(id))
                .put("recipe_version", r.recipeVersion)
                .put("confirmed_before", r.confirmed.isNotEmpty())
                .put("note", r.note ?: JSONObject.NULL)
                .put("note_ms", if (r.note != null) r.noteMs else JSONObject.NULL))
        }
    }
}
