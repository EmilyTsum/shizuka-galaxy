// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import dev.shizuka.galaxy.core.QleaLatency
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import org.json.JSONObject

/**
 * Typed CLI client over [RootShell], shared by [StatusHub], [QualityFragment],
 * and [ConnectionTile] so command arguments and JSON parsing live in one place.
 */
internal object ShizukaClient {
    fun readStatus(observe: Boolean = false): JSONObject =
        if (observe) RootShell.shizukaJson("status", "--observe") else RootShell.shizukaJson("status")

    fun readStatusNow(observe: Boolean = false): Now = Now(readStatus(observe))

    fun readClassicLocks(): JSONObject = RootShell.shizukaJson("lock")

    fun setClassicLock(address: String, mode: String, level: Int): JSONObject =
        RootShell.shizukaJson("lock", address, mode, level.toString())

    fun setLePriority(priority: QleaPriority): JSONObject =
        RootShell.shizukaJson(*lePriorityArgs(priority))

    fun setLeQuality(quality: QleaQuality): JSONObject =
        RootShell.shizukaJson(*leQualityArgs(quality))

    fun setLeLatency(latency: QleaLatency): JSONObject =
        RootShell.shizukaJson(*leLatencyArgs(latency))

    fun switchTransport(target: String, address: String): JSONObject =
        RootShell.shizukaJson(*transportArgs(target, address))

    fun setNotification(enabled: Boolean): JSONObject =
        RootShell.shizukaJson("notify", if (enabled) "on" else "off")

    fun lePriorityArgs(priority: QleaPriority): Array<String> = arrayOf("qlea", "priority", priority.key)

    fun leQualityArgs(quality: QleaQuality): Array<String> = arrayOf("qlea", "quality", quality.key)

    fun leLatencyArgs(latency: QleaLatency): Array<String> = arrayOf("qlea", "latency", latency.key)

    fun transportArgs(target: String, address: String): Array<String> = arrayOf("qlea", "transport", target, address)

    fun leRestartArgs(): Array<String> = arrayOf("qlea", "restart")
}
