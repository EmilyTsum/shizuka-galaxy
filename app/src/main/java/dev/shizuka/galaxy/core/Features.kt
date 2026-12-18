// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Features (design #5): each one is a set of vendor/system files patched on
 * the device (#7) and bind-mounted over the originals. A disabled feature is
 * never mounted.
 */
/** In the order the app and the CLI list them: Classic (aptX, then its lock), the controller, LE Audio. */
enum class FeatureId(val key: String) {
    APTX("aptx"),
    QUALITY_LOCK("quality_lock"),
    CONTROLLER_FW("controller_fw"),
    QHS("qhs"),
    QLEA("qlea");

    companion object {
        fun parse(s: String) = entries.firstOrNull { it.key == s }
    }
}

/** OFF: not mounted. TRIAL: mounted, rolls back unless confirmed (#6, #18). ON: mounted, re-applied at boot. */
enum class Phase {
    OFF, TRIAL, ON;

    companion object {
        fun parse(s: String): Phase? =
            entries.firstOrNull { it.name.equals(s, ignoreCase = true) }
    }
}

/**
 * One patched file, bind-mounted over [target] in each of [namespaces]:
 * "init" (init and the services it starts; a restarted zygote copies it) and
 * "zygote" (the running zygote64, for files under /apex, whose mounts do not
 * propagate from init).
 *
 * When a target is shared between features (e.g. libbluetooth_jni.so patched by
 * both aptx and qlea), [payload] and [payloadSha256] refer to the composed file
 * currently mounted, while [ownSha256] identifies this feature's own layer so
 * co-activating another feature does not invalidate this feature's confirmation.
 */
data class FeatureMount(
    val target: String,
    val stockSha256: String,
    val payload: String,
    val payloadSha256: String,
    val label: String,
    val namespaces: List<String> = listOf(INIT),
    val ownSha256: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("target", target).put("stock_sha256", stockSha256)
        .put("payload", payload).put("payload_sha256", payloadSha256).put("label", label)
        .put("namespaces", JSONArray(namespaces))
        .apply { if (ownSha256 != null) put("own_sha256", ownSha256) }

    companion object {
        const val INIT = "init"
        const val ZYGOTE = "zygote"

        fun parse(j: JSONObject) = FeatureMount(
            j.getString("target"), j.getString("stock_sha256"), j.getString("payload"),
            j.getString("payload_sha256"), j.getString("label"),
            j.optJSONArray("namespaces")?.let { a -> List(a.length()) { a.getString(it) } } ?: listOf(INIT),
            j.optStringOrNull("own_sha256"),
        )
    }
}

data class FeatureRecord(
    val phase: Phase = Phase.OFF,
    val mounts: List<FeatureMount> = emptyList(),
    /** Payload digests the user confirmed on this device; enabling one of these again skips the trial. */
    val confirmed: Set<String> = emptySet(),
    val trialDeadlineMs: Long = 0,
    /** Why the feature last went off by itself ("rolled back: trial expired"); null after the user's own changes. */
    val note: String? = null,
    /** When [note] was written (wall clock, ms). */
    val noteMs: Long = 0,
    /** Matches FeatureSpec.recipeVersion when [mounts] were built; missing in older files defaults to 1. */
    val recipeVersion: Int = 1,
) {
    /** Identifies exactly what is mounted: all payload hashes, in target order. */
    val digest: String get() = digestOf(mounts)

    fun toJson(): JSONObject = JSONObject()
        .put("phase", phase.name.lowercase(Locale.ROOT))
        .put("mounts", JSONArray(mounts.map { it.toJson() }))
        .put("confirmed", JSONArray(confirmed.sorted()))
        .put("trial_deadline_ms", trialDeadlineMs)
        .put("note", note ?: JSONObject.NULL)
        .put("note_ms", noteMs)
        .put("recipe_version", recipeVersion)

    companion object {
        fun digestOf(mounts: List<FeatureMount>) =
            mounts.sortedBy { it.target }.joinToString("+") { it.ownSha256 ?: it.payloadSha256 }

        fun parse(j: JSONObject) = FeatureRecord(
            phase = Phase.parse(j.optString("phase")) ?: Phase.OFF,
            mounts = j.optJSONArray("mounts")?.let { a -> (0 until a.length()).map { FeatureMount.parse(a.getJSONObject(it)) } }
                ?: emptyList(),
            confirmed = j.optJSONArray("confirmed")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                ?: emptySet(),
            trialDeadlineMs = j.optLong("trial_deadline_ms"),
            note = j.optStringOrNull("note"),
            noteMs = j.optLong("note_ms"),
            recipeVersion = j.optInt("recipe_version", 1),
        )
    }
}

/**
 * features.json. Nothing is mounted while the phone boots: the helper
 * re-applies ON features after boot (a mount made then, before a soft
 * reboot, broke the Bluetooth app's permissions once). TRIAL features are
 * rolled back by a reboot.
 */
object FeatureStore {
    val FILE = File(Paths.STATE_DIR, "features.json")
    /** The boot-time mount plan older versions wrote; removed so nothing reads it. */
    private val OLD_BOOT_PLAN = File(Paths.STATE_DIR, "boot-mounts")

    fun load(file: File = FILE): Map<FeatureId, FeatureRecord> {
        if (!file.isFile) return emptyMap()
        val j = JSONObject(file.readText()).optJSONObject("features") ?: return emptyMap()
        return j.keys().asSequence().mapNotNull { k ->
            val id = FeatureId.parse(k) ?: return@mapNotNull null
            val obj = j.optJSONObject(k) ?: return@mapNotNull null
            id to FeatureRecord.parse(obj)
        }.toMap()
    }

    fun toJson(records: Map<FeatureId, FeatureRecord>): JSONObject = JSONObject().put("schema", 1).put(
        "features", JSONObject().apply { records.forEach { (id, r) -> put(id.key, r.toJson()) } },
    )

    fun save(records: Map<FeatureId, FeatureRecord>, file: File = FILE) {
        file.parentFile?.let { RootFiles.ensureDir(it, 0b111_000_000) }
        RootFiles.writeAtomic(file, toJson(records).toString(2) + "\n", 0b110_000_000)
        if (file == FILE) OLD_BOOT_PLAN.delete()
    }
}
