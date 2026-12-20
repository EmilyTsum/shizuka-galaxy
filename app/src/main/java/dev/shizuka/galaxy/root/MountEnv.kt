// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import java.io.File

/**
 * Inspects mount namespaces for Zygisk saved-namespace snapshots and KernelSU
 * "Umount modules" isolation.
 *
 * Zygisk implementations can retain detached mount namespaces inside their
 * daemon file descriptors and clone new app processes from those snapshots
 * instead of the live `zygote64` namespace. Root managers with "Umount modules"
 * enabled can also strip mounts from child app processes.
 */
object MountEnv {
    data class SavedMountNs(
        val pid: Int,
        val procName: String,
        val fd: Int,
        val nsId: String,
    ) {
        val fdPath: String get() = "/proc/$pid/fd/$fd"
    }

    data class Diagnostic(
        val initNs: String?,
        val zygotePid: Int?,
        val zygoteNs: String?,
        val btPid: Int?,
        val btNs: String?,
        val zygiskDaemons: List<Pair<Int, String>>,
        val savedNamespaces: List<SavedMountNs>,
        val zygoteShizukaMounts: List<String>,
        val btShizukaMounts: List<String>,
    ) {
        val missingInBt: List<String>
            get() {
                val present = btShizukaMounts.toSet()
                return zygoteShizukaMounts.filter { it !in present }
            }

        val umountSuspected: Boolean
            get() = btPid != null && missingInBt.isNotEmpty()

        fun probeSummary(): String {
            val zygiskPart = if (zygiskDaemons.isEmpty()) {
                "none"
            } else {
                val names = zygiskDaemons.map { it.second }.distinct().joinToString(",")
                "$names (saved_ns=${savedNamespaces.size})"
            }
            val mountPart = when {
                btPid == null -> "bt=not running (zygote_mounts=${zygoteShizukaMounts.size})"
                missingInBt.isEmpty() -> "bt_mounts=${btShizukaMounts.size}/${zygoteShizukaMounts.size} OK"
                else -> {
                    val missing = missingInBt.joinToString(",") { it.substringAfterLast('/') }
                    "bt_mounts=${btShizukaMounts.size}/${zygoteShizukaMounts.size} MISSING: $missing (check KernelSU Umount modules / Zygisk)"
                }
            }
            val nsPart = "init=${initNs ?: "?"}, zygote=${zygoteNs ?: "?"}, bt=${btNs ?: "?"}"
            return "zygisk=$zygiskPart; $mountPart; $nsPart"
        }
    }

    private val ZYGISK_DAEMON_RE = Regex("^.*zygisk.*d(64|32)?$", RegexOption.IGNORE_CASE)
    private val KNOWN_ZYGISK_DAEMONS = setOf(
        "zygiskd",
        "zygiskd64",
        "zygiskd32",
        "rezygiskd",
        "neozygiskd",
        "nyazygiskd",
    )

    fun isZygiskDaemonName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(java.util.Locale.ROOT)
        return lower in KNOWN_ZYGISK_DAEMONS || ZYGISK_DAEMON_RE.matches(lower)
    }

    /** Extracts distinct mount target paths backed by Shizuka payloads from `/proc/<pid>/mountinfo`. */
    fun parseShizukaMountTargets(mountinfo: String): List<String> {
        val out = LinkedHashSet<String>()
        for (line in mountinfo.lineSequence()) {
            val fields = line.split(' ')
            if (fields.size < 5) continue
            if ("/adb/shizuka_galaxy/" in fields[3]) {
                out += fields[4]
            }
        }
        return out.toList()
    }

    /** Keeps valid `mnt:[...]` descriptors distinct from [initNs] and [zygoteNs], deduplicated by namespace ID. */
    fun filterSavedNamespaces(
        candidates: List<SavedMountNs>,
        initNs: String?,
        zygoteNs: String?,
    ): List<SavedMountNs> {
        val seen = HashSet<String>()
        val out = ArrayList<SavedMountNs>()
        for (c in candidates) {
            if (!c.nsId.startsWith("mnt:[")) continue
            if (c.nsId == initNs || c.nsId == zygoteNs) continue
            if (seen.add(c.nsId)) out += c
        }
        return out
    }

    private fun readProcessName(pid: Int): String? {
        val cmd = runCatching { File("/proc/$pid/cmdline").readBytes() }.getOrNull()
        if (cmd != null && cmd.isNotEmpty()) {
            val end = cmd.indexOf(0.toByte()).let { if (it < 0) cmd.size else it }
            if (end > 0) {
                val arg0 = String(cmd, 0, end, Charsets.UTF_8)
                val slash = arg0.lastIndexOf('/')
                return if (slash >= 0) arg0.substring(slash + 1) else arg0
            }
        }
        return runCatching { File("/proc/$pid/comm").readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun listZygiskDaemons(): List<Pair<Int, String>> {
        val entries = runCatching { File("/proc").list() }.getOrNull() ?: return emptyList()
        val out = ArrayList<Pair<Int, String>>()
        for (entry in entries) {
            val pid = entry.toIntOrNull() ?: continue
            val name = readProcessName(pid) ?: continue
            if (isZygiskDaemonName(name)) out += pid to name
        }
        return out.sortedBy { it.first }
    }

    private fun scanSavedNamespaces(
        daemons: List<Pair<Int, String>>,
        initNs: String?,
        zygoteNs: String?,
    ): List<SavedMountNs> {
        val candidates = ArrayList<SavedMountNs>()
        for ((pid, name) in daemons) {
            val fds = runCatching { File("/proc/$pid/fd").listFiles() }.getOrNull() ?: continue
            for (fdFile in fds) {
                val fd = fdFile.name.toIntOrNull() ?: continue
                val nsId = Sys.mountNsId(fdFile.path) ?: continue
                candidates += SavedMountNs(pid, name, fd, nsId)
            }
        }
        return filterSavedNamespaces(candidates, initNs, zygoteNs)
    }

    /** Returns unique saved mount namespaces held by running Zygisk daemons, if any. */
    fun findSavedNamespaces(): List<SavedMountNs> {
        val initNs = Sys.mountNsId("/proc/1/ns/mnt")
        val zygotePid = Sys.zygotePid()
        val zygoteNs = zygotePid?.let { Sys.mountNsId("/proc/$it/ns/mnt") }
        return scanSavedNamespaces(listZygiskDaemons(), initNs, zygoteNs)
    }

    private fun readShizukaMounts(pid: Int?): List<String> {
        if (pid == null) return emptyList()
        val text = runCatching { File("/proc/$pid/mountinfo").readText() }.getOrNull() ?: return emptyList()
        return parseShizukaMountTargets(text)
    }

    fun inspect(): Diagnostic {
        val initNs = Sys.mountNsId("/proc/1/ns/mnt")
        val zygotePid = Sys.zygotePid()
        val zygoteNs = zygotePid?.let { Sys.mountNsId("/proc/$it/ns/mnt") }
        val btPid = Sys.bluetoothPid()
        val btNs = btPid?.let { Sys.mountNsId("/proc/$it/ns/mnt") }
        val daemons = listZygiskDaemons()
        val saved = scanSavedNamespaces(daemons, initNs, zygoteNs)
        return Diagnostic(
            initNs = initNs,
            zygotePid = zygotePid,
            zygoteNs = zygoteNs,
            btPid = btPid,
            btNs = btNs,
            zygiskDaemons = daemons,
            savedNamespaces = saved,
            zygoteShizukaMounts = readShizukaMounts(zygotePid),
            btShizukaMounts = readShizukaMounts(btPid),
        )
    }
}
