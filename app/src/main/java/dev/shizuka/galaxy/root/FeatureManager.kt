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
 * init's namespace, restart the service, check the feature is live. The
 * first time a given payload is enabled on this device it runs as a trial:
 * unless confirmed (notification or `shizuka trial confirm`) it is rolled
 * back after the trial time, at once if the service crashes twice, and by a
 * reboot (trials are not in the boot plan). Confirmed features are mounted
 * by post-fs-data.sh on every boot; three crashes within two minutes turn
 * them off as well.
 */
class FeatureManager(
    specs: List<FeatureSpec>,
    private val log: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DEFAULT_TRIAL_S = 180
        private const val TRIAL_CRASHES = 2
        private const val ON_CRASHES = 3
        private const val ON_CRASH_WINDOW_MS = 120_000L
        private const val BOOT_STABLE_MS = 60_000L
        private val PAYLOAD_DIR = File(Paths.STATE_DIR, "payload")
        private val BOOT_GUARD = File(Paths.STATE_DIR, "boot-guard")
        private val BOOT_SKIPPED = File(Paths.STATE_DIR, "boot-skipped")
    }

    private val specs = specs.associateBy { it.id }
    private val records = FeatureStore.load().toMutableMap()
    private val unsupported = mutableMapOf<FeatureId, String?>()
    private val watchedPid = mutableMapOf<String, Int>()
    private val crashTimes = mutableMapOf<String, MutableList<Long>>()
    private val trialCrashes = mutableMapOf<FeatureId, Int>()
    private val startedElapsed = Sys.elapsedMs()
    private var bootGuardCleared = false

    private fun record(id: FeatureId) = records[id] ?: FeatureRecord()

    /** Brings the records in line with what is actually mounted (helper start, possibly after a reboot). */
    fun reconcile() {
        val skipped = BOOT_SKIPPED.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        for ((id, r) in records.toMap()) {
            if (r.phase == Phase.OFF) continue
            val live = r.mounts.isNotEmpty() && r.mounts.all { isMountedPayload(it) }
            if (live) {
                specs[id]?.let { watch(it.service) }
                log("${id.key}: ${r.phase.name.lowercase()} and mounted")
                continue
            }
            val partial = r.mounts.any { Sys.mountedInInit(it.target) }
            r.mounts.reversed().forEach { runCatching { Sys.unmountInInit(it.target) } }
            if (partial) specs[id]?.let { runCatching { Sys.restartService(it.service) } }
            val note = when (r.phase) {
                Phase.TRIAL -> "rolled back: rebooted during the trial"
                else -> "not applied at boot" + (skipped?.let { ": $it" } ?: "")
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

    private fun isMountedPayload(m: FeatureMount) =
        Sys.mountedInInit(m.target) && runCatching { Sys.sha256(Sys.initView(m.target)) }.getOrNull() == m.payloadSha256

    private fun watch(service: String) {
        Sys.servicePid(service)?.let { watchedPid[service] = it }
    }

    fun tick() {
        val now = clock()
        if (!bootGuardCleared && Sys.elapsedMs() - startedElapsed >= BOOT_STABLE_MS) {
            // This boot reached a stable system: let post-fs-data apply features again next time.
            runCatching { BOOT_GUARD.delete(); BOOT_SKIPPED.delete() }
            bootGuardCleared = true
        }
        checkCrashes(now)
        for ((id, r) in records.toMap()) {
            if (r.phase == Phase.TRIAL && now >= r.trialDeadlineMs) disable(id, "rolled back: the trial was not confirmed in time")
        }
        for ((reqId, body) in Requests.take()) {
            val answer = runCatching { handle(body ?: JSONObject()) }
                .getOrElse { JSONObject().put("ok", false).put("message", it.message ?: it.toString()) }
            Requests.answer(reqId, answer)
        }
    }

    private fun checkCrashes(now: Long) {
        for ((service, expected) in watchedPid.toMap()) {
            val pid = Sys.servicePid(service) ?: continue
            if (pid == expected) continue
            watchedPid[service] = pid
            val times = crashTimes.getOrPut(service) { mutableListOf() }
            times += now
            times.removeAll { now - it > ON_CRASH_WINDOW_MS }
            log("$service restarted unexpectedly ($expected -> $pid)")
            for ((id, r) in records.toMap()) {
                if (specs[id]?.service != service) continue
                when (r.phase) {
                    Phase.TRIAL -> {
                        val n = (trialCrashes[id] ?: 0) + 1
                        trialCrashes[id] = n
                        if (n >= TRIAL_CRASHES) disable(id, "rolled back: $service crashed $n times during the trial")
                    }
                    Phase.ON -> if (times.size >= ON_CRASHES) {
                        disable(id, "turned off: $service crashed ${times.size} times within two minutes")
                    }
                    Phase.OFF -> {}
                }
            }
        }
    }

    fun handle(req: JSONObject): JSONObject {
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
        spec.unsupportedReason()?.let { return fail("${id.key} is not supported: $it") }
        val mounts = try {
            spec.build(File(PAYLOAD_DIR, id.key))
        } catch (e: Unsupported) {
            return fail("${id.key} is not supported: ${e.message}")
        }
        try {
            for (m in mounts) {
                Sys.bindInInit(m.payload, m.target)
                if (!isMountedPayload(m)) throw IllegalStateException("${m.target} does not show the patched file after mounting")
            }
            val pid = Sys.restartService(spec.service)
            if (!spec.isLive(pid)) throw IllegalStateException("${spec.service} did not load the patched files")
            watchedPid[spec.service] = pid
        } catch (e: Exception) {
            mounts.reversed().forEach { runCatching { Sys.unmountInInit(it.target) } }
            runCatching { Sys.restartService(spec.service) }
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
        val errors = mutableListOf<String>()
        r.mounts.reversed().forEach { m -> runCatching { Sys.unmountInInit(m.target) }.onFailure { errors += "${it.message}" } }
        if (spec != null) {
            runCatching { watchedPid[spec.service] = Sys.restartService(spec.service) }.onFailure { errors += "${it.message}" }
        }
        for (m in r.mounts) {
            val sha = runCatching { Sys.sha256(Sys.initView(m.target)) }.getOrNull()
            if (sha != m.stockSha256) errors += "${m.target} is not back to stock (${sha?.take(16)})"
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
                .put("confirmed_before", r.confirmed.isNotEmpty())
                .put("note", r.note ?: JSONObject.NULL))
        }
    }
}
