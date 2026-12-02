// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.FeatureId
import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.FeatureRecord
import dev.shizuka.galaxy.core.FeatureStore
import dev.shizuka.galaxy.core.Paths
import dev.shizuka.galaxy.core.Phase
import dev.shizuka.galaxy.core.Requests
import java.io.File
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
 */
class FeatureManager(
    specs: List<FeatureSpec>,
    private val log: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Requests that are not about features (e.g. "codec"), answered by the helper. */
    private val otherRequest: (JSONObject) -> JSONObject? = { null },
) {
    companion object {
        const val DEFAULT_TRIAL_S = 180
        private const val TRIAL_CRASHES = 2
        private const val ON_CRASHES = 3
        private const val ON_CRASH_WINDOW_MS = 120_000L
        private const val BOOT_STABLE_MS = 60_000L
        private val PAYLOAD_DIR = File(Paths.STATE_DIR, "payload")
        private val SHARED_DIR = File(PAYLOAD_DIR, "shared")
        /** Left by older versions' boot-time mounting. */
        private val OLD_BOOT_FILES = listOf("boot-guard", "boot-skipped").map { File(Paths.STATE_DIR, it) }
    }

    private class ComposedTarget(
        val target: String,
        val stockSha256: String,
        val namespaces: List<String>,
        val payload: String,
        val payloadSha256: String,
        val mountsByFeature: Map<FeatureId, FeatureMount>,
    )

    private class Watched(val watch: Watch, var pid: Int, var crashes: Int?)

    private val specs = specs.associateBy { it.id }
    private val records = FeatureStore.load().toMutableMap()
    private val unsupported = mutableMapOf<FeatureId, String?>()
    private val watched = mutableMapOf<String, Watched>()
    private val crashTimes = mutableMapOf<String, MutableList<Long>>()
    private val trialCrashes = mutableMapOf<FeatureId, Int>()
    /** ON features not mounted (after a boot): applied together when the user asks. */
    private val pendingApply = mutableSetOf<FeatureId>()
    /** ON features already mounted when the helper started, to check they are loaded. */
    private val toVerify = mutableSetOf<FeatureId>()
    private var applyNotified = false

    private fun restart(list: List<FeatureSpec>, on: Boolean) {
        if (list.isEmpty()) return
        Restarts.run(list.map { it.restartPlan }.reduce { a, b -> a + b }) { list.forEach { it.whileBluetoothOff(on) } }
    }
    private val startedElapsed = Sys.elapsedMs()

    private fun record(id: FeatureId) = records[id] ?: FeatureRecord()

    /** Brings the records in line with what is actually mounted (helper start, possibly after a reboot). */
    fun reconcile() {
        Restarts.recover()
        OLD_BOOT_FILES.forEach { runCatching { it.delete() } }
        for ((id, r) in records.toMap()) {
            if (r.phase == Phase.OFF) continue
            val live = r.mounts.isNotEmpty() && r.mounts.all { isMountedPayload(it) }
            if (live) {
                specs[id]?.let { watchAll(it) }
                log("${id.key}: ${r.phase.name.lowercase()} and mounted")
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
                records[id] = r.copy(note = null)
                log("${id.key}: on, waiting to be applied")
                continue
            }
            val note = when (r.phase) {
                Phase.TRIAL -> "rolled back: rebooted during the trial"
                else -> "not applied at boot"
            }
            records[id] = r.copy(phase = Phase.OFF, mounts = emptyList(), trialDeadlineMs = 0, note = note)
            log("${id.key}: $note")
        }
        FeatureStore.save(records)
        refreshSupport()
    }

    private fun refreshSupport() {
        for ((id, spec) in specs) unsupported[id] = runCatching { spec.unsupportedReason() }.getOrElse { "check failed: ${it.message}" }
    }

    private fun nsPid(ns: String): Int? = runCatching { Sys.namespacePid(ns) }.getOrNull()

    private fun payloadIn(pid: Int, m: FeatureMount) =
        Sys.mountedIn(pid, m.target) && runCatching { Sys.sha256(Sys.view(pid, m.target)) }.getOrNull() == m.payloadSha256

    private fun isMountedPayload(m: FeatureMount) = m.namespaces.all { ns ->
        val pid = nsPid(ns) ?: return@all false
        payloadIn(pid, m)
    }

    private fun mountAll(mounts: List<FeatureMount>) {
        for (m in mounts) {
            for (ns in m.namespaces) {
                val pid = Sys.namespacePid(ns)
                if (!payloadIn(pid, m)) Sys.bindIn(pid, m.payload, m.target)
            }
            if (!isMountedPayload(m)) throw IllegalStateException("${m.target} does not show the patched file after mounting")
        }
    }

    private fun unmountAll(mounts: List<FeatureMount>, errors: MutableList<String>? = null) {
        for (m in mounts.reversed()) for (ns in m.namespaces.reversed()) {
            val pid = nsPid(ns) ?: continue
            runCatching { Sys.unmountIn(pid, m.target) }.onFailure { errors?.add("${it.message}") }
        }
    }

    private fun sharedSpec(id: FeatureId): SharedTargetSpec? = specs[id] as? SharedTargetSpec

    private fun sharedTargetsOf(id: FeatureId): Set<String> = sharedSpec(id)?.sharedTargets ?: emptySet()

    private fun activeMountedIds(excluding: Set<FeatureId> = emptySet()): Set<FeatureId> =
        records.entries.filter { (id, r) -> id !in excluding && r.phase != Phase.OFF && id !in pendingApply }
            .map { it.key }.toSet()

    /**
     * Composes [target] across all features in [activeIds] that implement [SharedTargetSpec]
     * and currently want to patch [target], layered by ascending [SharedTargetSpec.layerOrder].
     * Returns null when no contributor wants to patch [target].
     */
    private fun buildSharedTarget(target: String, activeIds: Set<FeatureId>): ComposedTarget? {
        val contributors = activeIds.mapNotNull { id ->
            val s = sharedSpec(id) ?: return@mapNotNull null
            if (target !in s.sharedTargets || !s.wantsSharedPatch(target)) return@mapNotNull null
            id to s
        }.sortedBy { (_, s) -> s.layerOrder(target) }
        if (contributors.isEmpty()) return null
        val stockSha = contributors.first().second.sharedStockSha256(target)
        require(contributors.all { it.second.sharedStockSha256(target) == stockSha }) {
            "$target: contributors disagree on stock SHA-256"
        }
        val namespaces = contributors.flatMap { it.second.sharedNamespaces(target) }.distinct()
        val stockFile = Sys.initView(target)
        if (!stockFile.isFile) throw Unsupported("$target not found")
        if (FeatureMount.INIT in namespaces && Sys.mountedInInit(target)) {
            throw Unsupported("$target cannot be shared while mounted in init")
        }
        val stockBytes = stockFile.readBytes()
        val actualSha = Sys.sha256(stockBytes)
        if (actualSha != stockSha) throw Unsupported("$target ${actualSha.take(16)}… is not the profiled build")
        var cur = stockBytes
        for ((_, s) in contributors) cur = s.applySharedLayer(target, cur)
        val label = Sys.label(stockFile)
        val finalSha = Sys.sha256(cur)
        val base = target.substringAfterLast('/')
        val dot = base.lastIndexOf('.')
        val fileName = if (dot > 0) "${base.substring(0, dot)}.${finalSha.take(16)}${base.substring(dot)}"
            else "$base.${finalSha.take(16)}"
        val out = File(SHARED_DIR, fileName)
        if (!out.isFile || runCatching { Sys.sha256(out) }.getOrNull() != finalSha) {
            writePayload(SHARED_DIR, fileName, cur, label)
        }
        val mountsByFeature = contributors.associate { (id, s) ->
            id to FeatureMount(target, stockSha, out.path, finalSha, label, namespaces, ownSha256 = s.ownContributionSha256(target))
        }
        return ComposedTarget(target, stockSha, namespaces, out.path, finalSha, mountsByFeature)
    }

    /** Atomically swaps a bind mount over [target] in [namespaces], or unmounts when [payload] is null. */
    private fun swapMount(target: String, namespaces: List<String>, payload: String?, payloadSha: String?) {
        for (ns in namespaces) {
            val pid = Sys.namespacePid(ns)
            if (payload == null || payloadSha == null) {
                Sys.unmountIn(pid, target)
                continue
            }
            val alreadyRight = Sys.mountedIn(pid, target) &&
                runCatching { Sys.sha256(Sys.view(pid, target)) }.getOrNull() == payloadSha
            if (!alreadyRight) {
                if (Sys.mountedIn(pid, target)) Sys.unmountIn(pid, target)
                Sys.bindIn(pid, payload, target)
            }
        }
    }

    private fun replaceTargetMount(mounts: List<FeatureMount>, target: String, replacement: FeatureMount?): List<FeatureMount> {
        val kept = mounts.filter { it.target != target }
        return if (replacement != null) kept + replacement else kept
    }

    private fun gcSharedPayloads() {
        if (!SHARED_DIR.isDirectory) return
        val referenced = records.values.flatMap { it.mounts }.map { it.payload }.toSet()
        SHARED_DIR.listFiles()?.forEach { f ->
            if (f.isFile && f.path !in referenced) runCatching { f.delete() }
        }
    }

    fun isFeatureActive(id: FeatureId): Boolean {
        val r = record(id)
        return r.phase != Phase.OFF && id !in pendingApply
    }

    /** True when [id] is ON or TRIAL (including pending post-reboot apply). */
    fun isFeatureEnabled(id: FeatureId): Boolean = record(id).phase != Phase.OFF

    private fun watchAll(spec: FeatureSpec) {
        for (w in spec.watches) {
            val pid = w.pid() ?: continue
            watched[w.name] = Watched(w, pid, if (w.countsCrashes) w.crashCount() else null)
        }
    }

    fun tick() {
        val now = clock()
        checkCrashes(now)
        for ((id, r) in records.toMap()) {
            if (r.phase == Phase.TRIAL && now >= r.trialDeadlineMs) disable(id, "rolled back: the trial was not confirmed in time")
        }
        verifyMounted()
        notifyPending()
        for ((reqId, body) in Requests.take()) {
            val answer = runCatching { handle(body ?: JSONObject()) }
                .getOrElse { JSONObject().put("ok", false).put("message", it.message ?: it.toString()) }
            Requests.answer(reqId, answer)
        }
    }

    /** Features mounted before the helper started: loaded, or waiting to be applied (restart only). */
    private fun verifyMounted() {
        val id = toVerify.firstOrNull() ?: return
        val spec = specs[id] ?: run { toVerify.remove(id); return }
        if (runCatching { spec.notReadyReason() }.getOrElse { it.message } != null) return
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
        if (waiting.any { id -> specs[id]?.let { runCatching { it.notReadyReason() }.getOrElse { e -> e.message } } != null }) return
        runCatching { AppBridge.applyAvailable(waiting.sortedBy { it.key }.map { it.key }) }
            .onFailure { log("apply notification failed: ${it.message}") }
        applyNotified = true
    }

    private fun checkCrashes(now: Long) {
        for ((name, w) in watched.toMap()) {
            val pid = w.watch.pid() ?: continue
            if (pid == w.pid) continue
            val count = if (w.watch.countsCrashes) w.watch.crashCount() else null
            val crashed = if (!w.watch.countsCrashes) true else count != null && w.crashes != null && count > w.crashes!!
            // Services restart on their own while the system comes up (a soft
            // reboot restarts the audio HAL): not crashes.
            val booting = Sys.elapsedMs() - startedElapsed < BOOT_STABLE_MS
            log("$name restarted (${w.pid} -> $pid)${if (crashed && !booting) ", counted as a crash" else if (crashed) ", during boot, not counted" else ""}")
            w.pid = pid
            w.crashes = count
            if (!crashed || booting) continue
            val times = crashTimes.getOrPut(name) { mutableListOf() }
            times += now
            times.removeAll { now - it > ON_CRASH_WINDOW_MS }
            for ((id, r) in records.toMap()) {
                if (specs[id]?.watches?.any { it.name == name } != true) continue
                when (r.phase) {
                    Phase.TRIAL -> {
                        val n = (trialCrashes[id] ?: 0) + 1
                        trialCrashes[id] = n
                        if (n >= TRIAL_CRASHES) disable(id, "rolled back: $name crashed $n times during the trial")
                    }
                    Phase.ON -> if (times.size >= ON_CRASHES) {
                        disable(id, "turned off: $name crashed ${times.size} times within two minutes")
                    }
                    Phase.OFF -> {}
                }
            }
        }
    }

    fun handle(req: JSONObject): JSONObject {
        val op = req.optString("op")
        if (op == "codec" || op == "qlea_config" || op == "transport_policy") {
            return otherRequest(req) ?: fail("$op is not available")
        }
        if (op == "apply") {
            val ids = pendingApply.toList()
            val r = applyPending(ids)
            if (ids.isNotEmpty()) runCatching { AppBridge.applyResult(r.optBoolean("ok"), r.optString("message")) }
            return r
        }
        val id = FeatureId.parse(req.optString("feature")) ?: return fail("unknown feature '${req.optString("feature")}'")
        return when (op) {
            "enable" -> enable(id, req.optInt("trial_seconds", DEFAULT_TRIAL_S))
            "disable" -> {
                if (record(id).phase == Phase.OFF) ok("${id.key} is already off")
                else disable(id, "turned off by the user")
            }
            "confirm" -> confirm(id)
            "rollback" -> {
                if (record(id).phase != Phase.TRIAL) fail("${id.key} is not in a trial")
                else disable(id, "rolled back by the user")
            }
            else -> fail("unknown operation '$op'")
        }
    }

    private fun ok(message: String) = JSONObject().put("ok", true).put("message", message)
    private fun fail(message: String) = JSONObject().put("ok", false).put("message", message)

    fun enable(id: FeatureId, trialSeconds: Int): JSONObject {
        val r = record(id)
        if (id in pendingApply) return applyPending(listOf(id))
        if (r.phase != Phase.OFF) return ok("${id.key} is already ${r.phase.name.lowercase()}")
        val spec = specs[id] ?: return fail("${id.key} is not available on this device")
        if (trialSeconds !in 60..900) return fail("trial time must be 60..900 seconds")
        return apply(id, spec, r, trialSeconds, reuse = emptyList())
    }

    /** Payloads from an earlier apply that still fit the current stock files and mount namespaces. */
    private fun reusable(spec: FeatureSpec, mounts: List<FeatureMount>): Boolean {
        val shared = (spec as? SharedTargetSpec)?.sharedTargets ?: emptySet()
        val exclusive = mounts.filter { it.target !in shared }
        return exclusive.isNotEmpty() && exclusive.all { m ->
            val f = File(m.payload)
            f.isFile && (spec.namespacesOf(m.target)?.let { it == m.namespaces } ?: true) && runCatching {
                Sys.sha256(f) == m.payloadSha256 && (payloadIn(1, m) || Sys.sha256(Sys.initView(m.target)) == m.stockSha256)
            }.getOrDefault(false)
        }
    }

    private fun apply(id: FeatureId, spec: FeatureSpec, r: FeatureRecord, trialSeconds: Int, reuse: List<FeatureMount>): JSONObject {
        spec.unsupportedReason()?.let { return failOff(id, r, "${id.key} is not supported: $it") }
        spec.notReadyReason()?.let { return failOff(id, r, "${id.key} cannot be applied now: $it") }
        val sharedTargets = sharedTargetsOf(id)
        val exclusiveReuse = reuse.filter { it.target !in sharedTargets }
        val exclusiveAlready = exclusiveReuse.isNotEmpty() && exclusiveReuse.all { isMountedPayload(it) }
        val activeBefore = activeMountedIds(excluding = setOf(id))
        val activeAfter = activeBefore + id
        val exclusiveMounts: List<FeatureMount>
        val composedTargets: Map<String, ComposedTarget?>
        try {
            exclusiveMounts = if (exclusiveAlready || reusable(spec, exclusiveReuse)) exclusiveReuse else spec.build(File(PAYLOAD_DIR, id.key))
            composedTargets = sharedTargets.associateWith { t -> buildSharedTarget(t, activeAfter) }
        } catch (e: Unsupported) {
            return failOff(id, r, "${id.key} is not supported: ${e.message}")
        } catch (e: Exception) {
            return failOff(id, r, "${id.key} could not be patched: ${e.message}")
        }
        val mounts = exclusiveMounts + composedTargets.values.mapNotNull { it?.mountsByFeature?.get(id) }
        // Two features never mount over the same exclusive file (qhs and controller_fw both replace the NVM).
        records.entries.firstOrNull { (other, o) ->
            other != id && o.phase != Phase.OFF && o.mounts.any { om ->
                exclusiveMounts.any { it.target == om.target }
            }
        }?.let { (other, _) -> return failOff(id, r, "${id.key} cannot be applied while ${other.key} is on: turn ${other.key} off first") }
        // Track co-active features whose shared mounts are updated so we can verify & restore cleanly.
        val coAffected = mutableMapOf<FeatureId, List<FeatureMount>>()
        for ((t, c) in composedTargets) {
            if (c == null) continue
            for ((otherId, otherMount) in c.mountsByFeature) {
                if (otherId == id) continue
                val base = coAffected[otherId] ?: record(otherId).mounts
                coAffected[otherId] = replaceTargetMount(base, t, otherMount)
            }
        }
        try {
            if (!exclusiveAlready) mountAll(exclusiveMounts)
            for ((t, c) in composedTargets) {
                val ns = c?.namespaces ?: sharedSpec(id)!!.sharedNamespaces(t)
                swapMount(t, ns, c?.payload, c?.payloadSha256)
            }
            restart(listOf(spec), true)
            if (!spec.isLive(mounts)) throw IllegalStateException("the restarted processes did not load the patched files")
            for ((otherId, otherMounts) in coAffected) {
                val otherSpec = specs[otherId] ?: continue
                if (!otherSpec.isLive(otherMounts)) throw IllegalStateException("${otherId.key} did not load the shared patched file")
            }
            watchAll(spec)
        } catch (e: Exception) {
            unmountAll(exclusiveMounts)
            for (t in sharedTargets) {
                val restored = runCatching { buildSharedTarget(t, activeBefore) }.getOrNull()
                val ns = restored?.namespaces ?: sharedSpec(id)!!.sharedNamespaces(t)
                runCatching { swapMount(t, ns, restored?.payload, restored?.payloadSha256) }
            }
            runCatching { restart(listOf(spec), false) }
            runCatching { watchAll(spec) }
            records[id] = r.copy(phase = Phase.OFF, mounts = emptyList(), note = "failed to apply: ${e.message}")
            FeatureStore.save(records)
            gcSharedPayloads()
            log("${id.key}: failed to apply: ${e.message}")
            return fail("${id.key} could not be applied and was reverted: ${e.message}")
        }
        val digest = FeatureRecord.digestOf(mounts)
        val trial = digest !in r.confirmed
        val deadline = if (trial) clock() + trialSeconds * 1000L else 0L
        records[id] = r.copy(
            phase = if (trial) Phase.TRIAL else Phase.ON, mounts = mounts, trialDeadlineMs = deadline,
            note = if (trial) "trial: confirm within $trialSeconds s or it is rolled back" else null,
        )
        for ((otherId, otherMounts) in coAffected) {
            records[otherId] = record(otherId).copy(mounts = otherMounts)
        }
        trialCrashes.remove(id)
        FeatureStore.save(records)
        gcSharedPayloads()
        refreshSupport()
        log("${id.key}: applied (${if (trial) "trial ${trialSeconds}s" else "confirmed before"}), payload ${digest.take(16)}")
        if (trial) runCatching { AppBridge.trialStarted(id.key, deadline) }
        return ok(if (trial) "${id.key} applied as a trial; confirm within $trialSeconds s (shizuka trial confirm)"
                  else "${id.key} applied")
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
        val oldExclusive = r.mounts.filter { it.target !in sharedTargets }
        val activeIds = activeMountedIds()
        val newExclusive: List<FeatureMount>
        val composedTargets: Map<String, ComposedTarget?>
        try {
            val initOld = if (plan.services.isNotEmpty()) oldExclusive.filter { FeatureMount.INIT in it.namespaces } else emptyList()
            unmountAll(initOld)
            newExclusive = spec.rebuild(File(PAYLOAD_DIR, id.key), oldExclusive, plan)
            composedTargets = sharedTargets.associateWith { t -> buildSharedTarget(t, activeIds) }
        } catch (e: Exception) {
            runCatching { mountAll(oldExclusive) }
            return fail("${id.key} reconfigure failed: ${e.message}")
        }
        val newMounts = newExclusive + composedTargets.values.mapNotNull { it?.mountsByFeature?.get(id) }
        val coAffected = mutableMapOf<FeatureId, List<FeatureMount>>()
        for ((t, c) in composedTargets) {
            for (otherId in activeIds) {
                if (otherId == id) continue
                if (t !in sharedTargetsOf(otherId)) continue
                val base = coAffected[otherId] ?: record(otherId).mounts
                coAffected[otherId] = replaceTargetMount(base, t, c?.mountsByFeature?.get(otherId))
            }
        }
        try {
            for (old in oldExclusive) {
                if (newExclusive.none { it.target == old.target }) unmountAll(listOf(old))
            }
            for (m in newExclusive) {
                swapMount(m.target, m.namespaces, m.payload, m.payloadSha256)
            }
            for ((t, c) in composedTargets) {
                val ns = c?.namespaces ?: sharedSpec(id)!!.sharedNamespaces(t)
                swapMount(t, ns, c?.payload, c?.payloadSha256)
            }
            Restarts.run(plan) { spec.whileBluetoothOff(true) }
            if (!spec.isLive(newMounts)) throw IllegalStateException("the restarted processes did not load the updated files")
            watchAll(spec)
        } catch (e: Exception) {
            log("${id.key}: reconfigure failed: ${e.message}")
            return fail("${id.key} reconfigure failed: ${e.message}")
        }
        val newDigest = FeatureRecord.digestOf(newMounts)
        val confirmed = if (r.phase == Phase.ON) r.confirmed + newDigest else r.confirmed
        records[id] = r.copy(mounts = newMounts, confirmed = confirmed)
        for ((otherId, otherMounts) in coAffected) {
            records[otherId] = record(otherId).copy(mounts = otherMounts)
        }
        FeatureStore.save(records)
        gcSharedPayloads()
        log("${id.key}: reconfigured, payload ${newDigest.take(16)}")
        return ok("${id.key} updated")
    }

    /**
     * Applies confirmed features that are on but not mounted (after a boot),
     * together: every payload mounted, then one restart of what any of them
     * needs. A feature that fails is unmounted and turned off; the rest stay.
     */
    fun applyPending(ids: List<FeatureId>): JSONObject {
        if (ids.isEmpty()) return ok("nothing to apply")
        val failed = mutableListOf<String>()
        val exclusiveBuilt = mutableListOf<Pair<FeatureId, List<FeatureMount>>>()
        for (id in ids.sortedBy { it.key }) {
            val spec = specs[id] ?: continue
            val r = record(id)
            val reason = runCatching { spec.unsupportedReason() ?: spec.notReadyReason() }.getOrElse { it.message }
            if (reason != null) {
                // Not ready (e.g. Bluetooth off): stays waiting; unsupported: off.
                if (runCatching { spec.unsupportedReason() }.getOrNull() != null) { failOff(id, r, "${id.key} is not supported: $reason"); pendingApply.remove(id) }
                failed += "${id.key} ($reason)"
                continue
            }
            try {
                val shared = sharedTargetsOf(id)
                val reuse = r.mounts.filter { it.target !in shared }
                val already = reuse.isNotEmpty() && reuse.all { isMountedPayload(it) }
                val mounts = if (already || reusable(spec, reuse)) reuse else spec.build(File(PAYLOAD_DIR, id.key))
                exclusiveBuilt += id to mounts
            } catch (e: Exception) {
                pendingApply.remove(id)
                failOff(id, r, "${id.key} could not be applied: ${e.message}")
                failed += "${id.key} (${e.message})"
            }
        }
        val activeBefore = activeMountedIds()
        val candidateIds = activeBefore + exclusiveBuilt.map { it.first }
        val touchedShared = exclusiveBuilt.flatMap { sharedTargetsOf(it.first) }.toSet()
        val composedMap = mutableMapOf<String, ComposedTarget?>()
        for (t in touchedShared) {
            runCatching { buildSharedTarget(t, candidateIds) }
                .onSuccess { composedMap[t] = it }
                .onFailure { log("shared target $t build failed: ${it.message}") }
        }
        val mounted = mutableListOf<Pair<FeatureId, List<FeatureMount>>>()
        for ((id, exMounts) in exclusiveBuilt) {
            val r = record(id)
            val sharedForId = sharedTargetsOf(id).mapNotNull { t -> composedMap[t]?.mountsByFeature?.get(id) }
            val fullMounts = exMounts + sharedForId
            try {
                if (FeatureRecord.digestOf(fullMounts) !in r.confirmed) {
                    throw Unsupported("the patched files changed since they were confirmed; turn it off and on again")
                }
                mountAll(exMounts)
                mounted += id to fullMounts
            } catch (e: Exception) {
                runCatching { unmountAll(exMounts) }
                pendingApply.remove(id)
                failOff(id, r, "${id.key} could not be applied: ${e.message}")
                failed += "${id.key} (${e.message})"
            }
        }
        // Recompose shared targets for the exact set of features that passed confirmation & mount.
        val finalActive = activeBefore + mounted.map { it.first }
        val finalComposed = touchedShared.associateWith { t -> runCatching { buildSharedTarget(t, finalActive) }.getOrNull() }
        for ((t, c) in finalComposed) {
            val ns = c?.namespaces ?: specs.values.filterIsInstance<SharedTargetSpec>()
                .firstOrNull { t in it.sharedTargets }?.sharedNamespaces(t) ?: continue
            runCatching { swapMount(t, ns, c?.payload, c?.payloadSha256) }
        }
        val finalMounted = mounted.map { (id, m) ->
            val shared = sharedTargetsOf(id)
            id to (m.filter { it.target !in shared } + shared.mapNotNull { t -> finalComposed[t]?.mountsByFeature?.get(id) })
        }
        val specsNow = finalMounted.mapNotNull { specs[it.first] }
        val restartError = runCatching { restart(specsNow, true) }.exceptionOrNull()
        val applied = mutableListOf<String>()
        val revert = mutableListOf<FeatureSpec>()
        val failedIds = mutableSetOf<FeatureId>()
        for ((id, mounts) in finalMounted) {
            val spec = specs.getValue(id)
            val live = restartError == null && runCatching { spec.isLive(mounts) }.getOrDefault(false)
            pendingApply.remove(id)
            if (live) {
                records[id] = record(id).copy(phase = Phase.ON, mounts = mounts, note = null)
                applied += id.key
            } else {
                val shared = sharedTargetsOf(id)
                unmountAll(mounts.filter { it.target !in shared })
                revert += spec
                failedIds += id
                val why = restartError?.message ?: "the restarted processes did not load the patched files"
                records[id] = record(id).copy(phase = Phase.OFF, mounts = emptyList(), note = "failed to apply: $why")
                failed += "${id.key} ($why)"
            }
        }
        if (failedIds.isNotEmpty() && touchedShared.isNotEmpty()) {
            val surviving = activeMountedIds()
            for (t in touchedShared) {
                val c = runCatching { buildSharedTarget(t, surviving) }.getOrNull()
                val ns = c?.namespaces ?: specs.values.filterIsInstance<SharedTargetSpec>()
                    .firstOrNull { t in it.sharedTargets }?.sharedNamespaces(t) ?: continue
                runCatching { swapMount(t, ns, c?.payload, c?.payloadSha256) }
                for (sid in surviving) {
                    if (t in sharedTargetsOf(sid)) {
                        records[sid] = record(sid).copy(mounts = replaceTargetMount(record(sid).mounts, t, c?.mountsByFeature?.get(sid)))
                    }
                }
            }
        } else {
            for ((t, c) in finalComposed) {
                for (oid in activeBefore) {
                    if (t in sharedTargetsOf(oid)) {
                        records[oid] = record(oid).copy(mounts = replaceTargetMount(record(oid).mounts, t, c?.mountsByFeature?.get(oid)))
                    }
                }
            }
        }
        runCatching { restart(revert, false) }
        specsNow.forEach { runCatching { watchAll(it) } }
        FeatureStore.save(records)
        gcSharedPayloads()
        refreshSupport()
        val message = buildString {
            if (applied.isNotEmpty()) append("applied: ${applied.joinToString()}")
            if (failed.isNotEmpty()) { if (isNotEmpty()) append("; "); append("not applied: ${failed.joinToString()}") }
        }
        log("apply: $message")
        return JSONObject().put("ok", failed.isEmpty()).put("message", message)
    }

    private fun failOff(id: FeatureId, r: FeatureRecord, message: String): JSONObject {
        if (r.phase != Phase.OFF || r.note != message) {
            records[id] = r.copy(phase = Phase.OFF, mounts = emptyList(), trialDeadlineMs = 0, note = message)
            FeatureStore.save(records)
        }
        log(message)
        return fail(message)
    }

    fun confirm(id: FeatureId): JSONObject {
        val r = record(id)
        if (r.phase != Phase.TRIAL) return fail("${id.key} is not in a trial")
        records[id] = r.copy(phase = Phase.ON, confirmed = r.confirmed + r.digest, trialDeadlineMs = 0, note = "confirmed")
        FeatureStore.save(records)
        log("${id.key}: confirmed, payload ${r.digest.take(16)}")
        runCatching { AppBridge.trialEnded(id.key, "confirmed", null) }
        return ok("${id.key} confirmed; it stays on after reboots")
    }

    fun disable(id: FeatureId, note: String): JSONObject {
        val r = record(id)
        val spec = specs[id]
        val sharedTargets = sharedTargetsOf(id)
        val exclusiveMounts = r.mounts.filter { it.target !in sharedTargets }
        val sharedMounts = r.mounts.filter { it.target in sharedTargets }
        val mounted = r.mounts.any { m -> m.namespaces.any { ns -> nsPid(ns)?.let { Sys.mountedIn(it, m.target) } == true } }
        pendingApply.remove(id)
        toVerify.remove(id)
        val errors = mutableListOf<String>()
        unmountAll(exclusiveMounts, errors)
        val remaining = activeMountedIds(excluding = setOf(id))
        val recomposed = mutableMapOf<String, ComposedTarget?>()
        for (m in sharedMounts) {
            val c = runCatching { buildSharedTarget(m.target, remaining) }
                .onFailure { errors += "${m.target}: ${it.message}" }
                .getOrNull()
            recomposed[m.target] = c
            runCatching { swapMount(m.target, m.namespaces, c?.payload, c?.payloadSha256) }
                .onFailure { errors += "${it.message}" }
            for (otherId in remaining) {
                if (m.target in sharedTargetsOf(otherId)) {
                    records[otherId] = record(otherId).copy(
                        mounts = replaceTargetMount(record(otherId).mounts, m.target, c?.mountsByFeature?.get(otherId))
                    )
                }
            }
        }
        // Not mounted (waiting to be applied): nothing to restart.
        if (spec != null && mounted) {
            runCatching { restart(listOf(spec), false) }.onFailure { errors += "${it.message}" }
            runCatching { watchAll(spec) }
        }
        for (m in exclusiveMounts) for (ns in m.namespaces) {
            val pid = nsPid(ns) ?: continue
            val sha = runCatching { Sys.sha256(Sys.view(pid, m.target)) }.getOrNull()
            if (sha != m.stockSha256) errors += "${m.target} is not back to stock in $ns (${sha?.take(16)})"
        }
        for (m in sharedMounts) for (ns in m.namespaces) {
            val pid = nsPid(ns) ?: continue
            val expected = recomposed[m.target]?.payloadSha256 ?: m.stockSha256
            val sha = runCatching { Sys.sha256(Sys.view(pid, m.target)) }.getOrNull()
            if (sha != expected) errors += "${m.target} has unexpected hash in $ns (${sha?.take(16)})"
        }
        val wasTrial = r.phase == Phase.TRIAL
        val finalNote = if (errors.isEmpty()) note else "$note; problems: ${errors.joinToString("; ")}"
        records[id] = r.copy(phase = Phase.OFF, mounts = emptyList(), trialDeadlineMs = 0, note = finalNote)
        trialCrashes.remove(id)
        FeatureStore.save(records)
        gcSharedPayloads()
        refreshSupport()
        log("${id.key}: $finalNote")
        if (wasTrial) runCatching { AppBridge.trialEnded(id.key, "rolled_back", finalNote) }
        return JSONObject().put("ok", errors.isEmpty()).put("message", "${id.key}: $finalNote")
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        val now = clock()
        for (id in FeatureId.entries) {
            val r = record(id)
            put(id.key, JSONObject()
                .put("phase", r.phase.name.lowercase())
                .put("available", specs.containsKey(id) && (unsupported[id] == null || r.phase != Phase.OFF))
                .put("unsupported_reason", if (specs.containsKey(id)) unsupported[id] ?: JSONObject.NULL else "not available for this device")
                .put("trial_remaining_s", if (r.phase == Phase.TRIAL) ((r.trialDeadlineMs - now).coerceAtLeast(0) / 1000) else JSONObject.NULL)
                .put("payload", if (r.phase == Phase.OFF) JSONObject.NULL else r.digest.take(16))
                .put("pending_apply", id in pendingApply)
                .put("confirmed_before", r.confirmed.isNotEmpty())
                .put("note", r.note ?: JSONObject.NULL))
        }
    }
}
