// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Features (design #5): each one is a set of vendor/system files patched on
 * the device (#7) and bind-mounted over the originals. A disabled feature is
 * never mounted.
 */
enum class FeatureId(val key: String) {
    QUALITY_LOCK("quality_lock"),
    APTX("aptx"),
    QHS("qhs"),
    CONTROLLER_FW("controller_fw");

    companion object {
        fun parse(s: String) = entries.firstOrNull { it.key == s }
    }
}

/** OFF: not mounted. TRIAL: mounted, rolls back unless confirmed (#6, #18). ON: mounted, re-applied at boot. */
enum class Phase { OFF, TRIAL, ON }

/**
 * One patched file, bind-mounted over [target] in each of [namespaces]:
 * "init" (init and the services it starts; a restarted zygote copies it) and
 * "zygote" (the running zygote64, for files under /apex, whose mounts do not
 * propagate from init).
 */
data class FeatureMount(
    val target: String,
    val stockSha256: String,
    val payload: String,
    val payloadSha256: String,
    val label: String,
    val namespaces: List<String> = listOf(INIT),
) {
    /** post-fs-data runs before zygote exists, so only init-only mounts can be made there. */
    val bootMountable: Boolean get() = namespaces == listOf(INIT)

    fun toJson(): JSONObject = JSONObject().put("target", target).put("stock_sha256", stockSha256)
        .put("payload", payload).put("payload_sha256", payloadSha256).put("label", label)
        .put("namespaces", JSONArray(namespaces))

    companion object {
        const val INIT = "init"
        const val ZYGOTE = "zygote"

        fun parse(j: JSONObject) = FeatureMount(
            j.getString("target"), j.getString("stock_sha256"), j.getString("payload"),
            j.getString("payload_sha256"), j.getString("label"),
            j.optJSONArray("namespaces")?.let { a -> List(a.length()) { a.getString(it) } } ?: listOf(INIT),
        )
    }
}

data class FeatureRecord(
    val phase: Phase = Phase.OFF,
    val mounts: List<FeatureMount> = emptyList(),
    /** Payload digests the user confirmed on this device; enabling one of these again skips the trial. */
    val confirmed: Set<String> = emptySet(),
    val trialDeadlineMs: Long = 0,
    /** Last outcome, for status ("rolled back: trial expired"). */
    val note: String? = null,
) {
    /** Identifies exactly what is mounted: all payload hashes, in target order. */
    val digest: String get() = digestOf(mounts)

    fun toJson(): JSONObject = JSONObject()
        .put("phase", phase.name.lowercase())
        .put("mounts", JSONArray(mounts.map { it.toJson() }))
        .put("confirmed", JSONArray(confirmed.sorted()))
        .put("trial_deadline_ms", trialDeadlineMs)
        .put("note", note ?: JSONObject.NULL)

    companion object {
        fun digestOf(mounts: List<FeatureMount>) =
            mounts.sortedBy { it.target }.joinToString("+") { it.payloadSha256 }

        fun parse(j: JSONObject) = FeatureRecord(
            phase = Phase.valueOf(j.getString("phase").uppercase()),
            mounts = j.optJSONArray("mounts")?.let { a -> (0 until a.length()).map { FeatureMount.parse(a.getJSONObject(it)) } }
                ?: emptyList(),
            confirmed = j.optJSONArray("confirmed")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                ?: emptySet(),
            trialDeadlineMs = j.optLong("trial_deadline_ms"),
            note = j.optString("note").takeIf { it.isNotEmpty() && !j.isNull("note") },
        )
    }
}

/**
 * features.json plus boot-mounts, the plan module/post-fs-data.sh reads to
 * re-apply ON features before the audio HAL starts. TRIAL features are left
 * out of the plan, so a reboot during a trial is a rollback. Features with a
 * zygote mount are not in it either: the helper re-applies them after boot.
 */
object FeatureStore {
    val FILE = File(Paths.STATE_DIR, "features.json")
    val BOOT_PLAN = File(Paths.STATE_DIR, "boot-mounts")

    fun load(file: File = FILE): Map<FeatureId, FeatureRecord> {
        if (!file.isFile) return emptyMap()
        val j = JSONObject(file.readText()).getJSONObject("features")
        return j.keys().asSequence().mapNotNull { k -> FeatureId.parse(k)?.let { it to FeatureRecord.parse(j.getJSONObject(k)) } }
            .toMap()
    }

    fun toJson(records: Map<FeatureId, FeatureRecord>): JSONObject = JSONObject().put("schema", 1).put(
        "features", JSONObject().apply { records.forEach { (id, r) -> put(id.key, r.toJson()) } },
    )

    /** One line per mount of an ON feature: "<feature> <target> <stock sha> <payload> <payload sha> <label>". */
    fun bootPlan(records: Map<FeatureId, FeatureRecord>): String = records.entries
        .filter { it.value.phase == Phase.ON && it.value.mounts.all { m -> m.bootMountable } }
        .sortedBy { it.key.key }
        .flatMap { (id, r) -> r.mounts.map { "${id.key} ${it.target} ${it.stockSha256} ${it.payload} ${it.payloadSha256} ${it.label}" } }
        .joinToString("") { "$it\n" }

    fun save(records: Map<FeatureId, FeatureRecord>) {
        RootFiles.writeAtomic(FILE, toJson(records).toString(2) + "\n", 0b110_000_000)
        RootFiles.writeAtomic(BOOT_PLAN, bootPlan(records), 0b110_000_000)
    }
}
