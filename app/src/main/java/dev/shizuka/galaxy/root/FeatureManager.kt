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
 * twice, and by a reboot (trials are not re-applied). Confirmed features are
 * re-applied by the helper after every boot, once Bluetooth is up; nothing is
 * mounted while the phone boots. Three crashes within two minutes turn them
 * off.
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
        private const val LATE_STABLE_MS = 20_000L
        private val PAYLOAD_DIR = File(Paths.STATE_DIR, "payload")
        /** Left by older versions' boot-time mounting. */
        private val OLD_BOOT_FILES = listOf("boot-guard", "boot-skipped").map { File(Paths.STATE_DIR, it) }
    }

    private class Watched(val watch: Watch, var pid: Int, var crashes: Int?)

    private val specs = specs.associateBy { it.id }
    private val records = FeatureStore.load().toMutableMap()
    private val unsupported = mutableMapOf<FeatureId, String?>()
    private val watched = mutableMapOf<String, Watched>()
    private val crashTimes = mutableMapOf<String, MutableList<Long>>()
    private val trialCrashes = mutableMapOf<FeatureId, Int>()
    /** ON features not mounted at boot, waiting to be re-applied once Bluetooth is up. */
    private val pendingLate = mutableSetOf<FeatureId>()
    /** Features mounted before the helper started whose loading was already checked once. */
    private val loadChecked = mutableSetOf<FeatureId>()
    private var lateReadySince = 0L
    private val startedElapsed = Sys.elapsedMs()

    private fun record(id: FeatureId) = records[id] ?: FeatureRecord()

    /** Brings the records in line with what is actually mounted (helper start, possibly after a reboot). */
    fun reconcile() {
        OLD_BOOT_FILES.forEach { runCatching { it.delete() } }
        for ((id, r) in records.toMap()) {
            if (r.phase == Phase.OFF) continue
            val live = r.mounts.isNotEmpty() && r.mounts.all { isMountedPayload(it) }
            if (live) {
                specs[id]?.let { watchAll(it) }
                log("${id.key}: ${r.phase.name.lowercase()} and mounted")
                // Mounted before this helper started (the helper was restarted, e.g. by
                // an app update): check what reads the files loaded them, restart it if not.
                if (r.phase == Phase.ON && specs[id] != null) {
                    pendingLate += id
                    records[id] = r.copy(note = "checking it was loaded")
                }
                continue
            }
            val partial = r.mounts.any { m -> m.namespaces.any { ns -> nsPid(ns)?.let { Sys.mountedIn(it, m.target) } == true } }
            unmountAll(r.mounts)
            if (partial) specs[id]?.let { s -> runCatching { s.restart(false) } }
            // After a reboot: ON features are re-applied once Bluetooth is up.
            if (r.phase == Phase.ON && specs[id] != null) {
                pendingLate += id
                records[id] = r.copy(note = "waiting to be re-applied after boot")
                log("${id.key}: will be re-applied once Bluetooth is up")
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
        applyLate()
        for ((reqId, body) in Requests.take()) {
            val answer = runCatching { handle(body ?: JSONObject()) }
                .getOrElse { JSONObject().put("ok", false).put("message", it.message ?: it.toString()) }
            Requests.answer(reqId, answer)
        }
    }

    /** Re-applies confirmed zygote features once the system has been ready (boot done, Bluetooth on) for a while. */
    private fun applyLate() {
        if (pendingLate.isEmpty()) return
        val id = pendingLate.first()
        val spec = specs[id] ?: run { pendingLate.remove(id); return }
        val reason = runCatching { spec.notReadyReason() }.getOrElse { it.message }
        if (reason != null) {
            lateReadySince = 0
            val r = record(id)
            val note = "waiting to be re-applied after boot: $reason"
            if (r.note != note) { records[id] = r.copy(note = note); FeatureStore.save(records) }
            return
        }
        val r = record(id)
        // Already mounted when the helper started: when the processes that read
        // the files loaded the payloads, there is nothing to restart.
        if (id !in loadChecked && r.mounts.isNotEmpty() && r.mounts.all { isMountedPayload(it) }) {
            loadChecked += id
            if (runCatching { spec.isLive(r.mounts) }.getOrDefault(false)) {
                pendingLate.remove(id)
                lateReadySince = 0
                watchAll(spec)
                records[id] = r.copy(note = "loaded at boot")
                FeatureStore.save(records)
                log("${id.key}: mounted at boot and loaded, no restart needed")
                return
            }
            log("${id.key}: mounted at boot but not loaded; restarting what loads it")
        }
        val now = Sys.elapsedMs()
        if (lateReadySince == 0L) lateReadySince = now
        if (now - lateReadySince < LATE_STABLE_MS) return
        pendingLate.remove(id)
        lateReadySince = 0
        records[id] = r.copy(phase = Phase.OFF, mounts = emptyList())
        val result = apply(id, spec, r, DEFAULT_TRIAL_S, reuse = r.mounts)
        log("${id.key}: after boot: ${result.optString("message")}")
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
        if (req.optString("op") == "codec") return otherRequest(req) ?: fail("codec selection is not available")
        val id = FeatureId.parse(req.optString("feature")) ?: return fail("unknown feature '${req.optString("feature")}'")
        return when (req.optString("op")) {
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
            else -> fail("unknown operation '${req.optString("op")}'")
        }
    }

    private fun ok(message: String) = JSONObject().put("ok", true).put("message", message)
    private fun fail(message: String) = JSONObject().put("ok", false).put("message", message)

    fun enable(id: FeatureId, trialSeconds: Int): JSONObject {
        val r = record(id)
        if (r.phase != Phase.OFF) return ok("${id.key} is already ${r.phase.name.lowercase()}")
        val spec = specs[id] ?: return fail("${id.key} is not available on this device")
        if (trialSeconds !in 60..900) return fail("trial time must be 60..900 seconds")
        pendingLate.remove(id)
        return apply(id, spec, r, trialSeconds, reuse = emptyList())
    }

    /** Payloads from an earlier apply that still fit the current stock files. */
    private fun reusable(mounts: List<FeatureMount>): Boolean = mounts.isNotEmpty() && mounts.all { m ->
        val f = File(m.payload)
        f.isFile && runCatching {
            Sys.sha256(f) == m.payloadSha256 && (payloadIn(1, m) || Sys.sha256(Sys.initView(m.target)) == m.stockSha256)
        }.getOrDefault(false)
    }

    private fun apply(id: FeatureId, spec: FeatureSpec, r: FeatureRecord, trialSeconds: Int, reuse: List<FeatureMount>): JSONObject {
        spec.unsupportedReason()?.let { return failOff(id, r, "${id.key} is not supported: $it") }
        spec.notReadyReason()?.let { return failOff(id, r, "${id.key} cannot be applied now: $it") }
        // Payloads still mounted from before the helper started: only the restart is left.
        val alreadyMounted = reuse.isNotEmpty() && reuse.all { isMountedPayload(it) }
        val mounts = try {
            if (alreadyMounted || reusable(reuse)) reuse else spec.build(File(PAYLOAD_DIR, id.key))
        } catch (e: Unsupported) {
            return failOff(id, r, "${id.key} is not supported: ${e.message}")
        } catch (e: Exception) {
            return failOff(id, r, "${id.key} could not be patched: ${e.message}")
        }
        // Two features never mount over the same file (qhs and controller_fw both replace the NVM).
        records.entries.firstOrNull { (other, o) ->
            other != id && o.phase != Phase.OFF && o.mounts.any { om -> mounts.any { it.target == om.target } }
        }?.let { (other, _) -> return failOff(id, r, "${id.key} cannot be applied while ${other.key} is on: turn ${other.key} off first") }
        try {
            if (!alreadyMounted) mountAll(mounts)
            spec.restart(true)
            if (!spec.isLive(mounts)) throw IllegalStateException("the restarted processes did not load the patched files")
            watchAll(spec)
        } catch (e: Exception) {
            unmountAll(mounts)
            runCatching { spec.restart(false) }
            runCatching { watchAll(spec) }
            records[id] = r.copy(phase = Phase.OFF, mounts = emptyList(), note = "failed to apply: ${e.message}")
            FeatureStore.save(records)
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
        trialCrashes.remove(id)
        FeatureStore.save(records)
        refreshSupport()
        log("${id.key}: applied (${if (trial) "trial ${trialSeconds}s" else "confirmed before"}), payload ${digest.take(16)}")
        if (trial) runCatching { AppBridge.trialStarted(id.key, deadline) }
        return ok(if (trial) "${id.key} applied as a trial; confirm within $trialSeconds s (shizuka trial confirm)"
                  else "${id.key} applied")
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
        pendingLate.remove(id)
        val errors = mutableListOf<String>()
        unmountAll(r.mounts, errors)
        if (spec != null) {
            runCatching { spec.restart(false) }.onFailure { errors += "${it.message}" }
            runCatching { watchAll(spec) }
        }
        for (m in r.mounts) for (ns in m.namespaces) {
            val pid = nsPid(ns) ?: continue
            val sha = runCatching { Sys.sha256(Sys.view(pid, m.target)) }.getOrNull()
            if (sha != m.stockSha256) errors += "${m.target} is not back to stock in $ns (${sha?.take(16)})"
        }
        val wasTrial = r.phase == Phase.TRIAL
        val finalNote = if (errors.isEmpty()) note else "$note; problems: ${errors.joinToString("; ")}"
        records[id] = r.copy(phase = Phase.OFF, mounts = emptyList(), trialDeadlineMs = 0, note = finalNote)
        trialCrashes.remove(id)
        FeatureStore.save(records)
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
                .put("pending_after_boot", id in pendingLate)
                .put("confirmed_before", r.confirmed.isNotEmpty())
                .put("note", r.note ?: JSONObject.NULL))
        }
    }
}
