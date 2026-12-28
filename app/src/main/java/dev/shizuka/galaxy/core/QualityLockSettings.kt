// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import java.util.Locale
import org.json.JSONObject

/** Modes the quality lock distinguishes (design #8). LL is never locked. */
enum class LockMode(val key: String) {
    HQ96("hq96"), HQ48("hq48"), LOSSLESS("lossless");

    companion object {
        fun parse(s: String): LockMode? = entries.firstOrNull { it.key == s.lowercase(Locale.ROOT) }
    }
}

/** Per earbud × mode levels (0 = off, 1..5 = locked br_level) and user toggles. */
data class QualityLockSettings(
    val levels: Map<String, Map<LockMode, Int>>,
    val statusNotification: Boolean = false,
    val qlea: QleaSettings = QleaSettings(),
    /** Switch the active earbud to aptX Lossless 44.1 kHz / 16 bit when it connects. */
    val autoLossless: Boolean = false,
) {
    fun level(address: String, mode: LockMode): Int = levels[normalize(address)]?.get(mode) ?: 0

    fun with(address: String, mode: LockMode, level: Int): QualityLockSettings {
        require(level in 0..5) { "level must be 0..5" }
        val key = normalize(address)
        val device = (levels[key] ?: emptyMap()).toMutableMap()
        if (level == 0) device.remove(mode) else device[mode] = level
        val all = levels.toMutableMap()
        if (device.isEmpty()) all.remove(key) else all[key] = device
        return copy(levels = all)
    }

    fun withStatusNotification(enabled: Boolean): QualityLockSettings = copy(statusNotification = enabled)

    fun withAutoLossless(enabled: Boolean): QualityLockSettings = copy(autoLossless = enabled)

    fun withQlea(qlea: QleaSettings): QualityLockSettings = copy(qlea = qlea)

    fun toJson(): JSONObject = JSONObject()
        .put("schema", 1)
        .put("status_notification", statusNotification)
        .put("auto_lossless", autoLossless)
        .put("qlea", qlea.toJson())
        .put("quality_lock", JSONObject().also { q ->
            levels.toSortedMap().forEach { (addr, modes) ->
                q.put(addr, JSONObject().also { m -> modes.forEach { (mode, lv) -> m.put(mode.key, lv) } })
            }
        })

    companion object {
        val FILE = File(Paths.STATE_DIR, "settings.json")

        fun normalize(address: String): String = address.uppercase(Locale.ROOT)

        fun parse(text: String): QualityLockSettings {
            val root = JSONObject(text)
            val notify = root.optBoolean("status_notification", false)
            val autoLossless = root.optBoolean("auto_lossless", false)
            val qlea = QleaSettings.parse(root.optJSONObject("qlea"))
            val q = root.optJSONObject("quality_lock") ?: return QualityLockSettings(emptyMap(), notify, qlea, autoLossless)
            val out = mutableMapOf<String, Map<LockMode, Int>>()
            q.keys().forEach { addr ->
                val m = q.optJSONObject(addr) ?: return@forEach
                val norm = normalize(addr)
                val modes = (out[norm] ?: emptyMap()).toMutableMap()
                LockMode.entries.forEach { mode ->
                    m.intOrNull(mode.key)?.takeIf { it in 1..5 }?.let { modes[mode] = it }
                }
                if (modes.isNotEmpty()) out[norm] = modes
            }
            return QualityLockSettings(out, notify, qlea, autoLossless)
        }

        fun load(file: File = FILE): QualityLockSettings =
            if (file.isFile) parse(file.readText()) else QualityLockSettings(emptyMap())

        fun save(settings: QualityLockSettings, file: File = FILE) {
            file.parentFile?.let { RootFiles.ensureDir(it, 0b111_000_000) }
            RootFiles.writeAtomic(file, settings.toJson().toString(2) + "\n", 0b110_000_000)
        }
    }
}
