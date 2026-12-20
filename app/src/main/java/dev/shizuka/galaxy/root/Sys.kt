// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.system.Os
import dev.shizuka.galaxy.core.RootFiles
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Root-side process, mount and service helpers. Mounts always go to init's mount namespace. */
object Sys {
    data class Out(val code: Int, val text: String)

    fun run(vararg cmd: String, timeoutS: Long = 30): Out =
        runProcess(ProcessBuilder(*cmd), timeoutS * 1000L, "timeout: ${cmd.joinToString(" ")}")

    /**
     * Runs [pb] with stdout+stderr drained on a background thread so [Process.waitFor]
     * always enforces [timeoutMs] even if the child stalls or fills the pipe buffer.
     */
    fun runProcess(pb: ProcessBuilder, timeoutMs: Long, timeoutText: String = "timeout"): Out {
        pb.redirectErrorStream(true)
        val p = pb.start()
        val buf = StringBuffer()
        val maxChars = 4 * 1024 * 1024
        var drainer: Thread? = null
        try {
            runCatching { p.outputStream.close() }
            drainer = Thread({
                runCatching {
                    p.inputStream.bufferedReader().use { r ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val n = r.read(chunk)
                            if (n < 0) break
                            if (buf.length < maxChars) {
                                val take = minOf(n, maxChars - buf.length)
                                buf.append(chunk, 0, take)
                            }
                        }
                    }
                }
            }, "proc-drain").apply { isDaemon = true; start() }
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                runCatching { p.inputStream.close() }
                runCatching { drainer.join(500) }
                return Out(-1, timeoutText)
            }
            runCatching { drainer.join(1000) }
            return Out(p.exitValue(), buf.toString().trim())
        } catch (t: Throwable) {
            p.destroyForcibly()
            runCatching { p.inputStream.close() }
            runCatching { drainer?.join(500) }
            throw t
        }
    }

    fun check(vararg cmd: String): String {
        val o = run(*cmd)
        if (o.code != 0) throw IOException("${cmd.joinToString(" ")} failed (${o.code}): ${o.text}")
        return o.text
    }

    /** [path] as init sees it, whatever namespace this process is in. */
    fun initView(path: String) = File("/proc/1/root$path")

    /** [path] as process [pid] sees it. */
    fun view(pid: Int, path: String) = File("/proc/$pid/root$path")

    /**
     * Whether [target] is a mount point that process [pid] actually sees. A
     * mount covered by a later one on a parent directory (e.g. an overlay a
     * root manager mounts afterwards) is listed in mountinfo but resolves to
     * nothing, so the mount's device must also be the file's.
     */
    fun mountedIn(pid: Int, target: String): Boolean {
        val dev = runCatching { Os.stat(view(pid, target).path).st_dev }.getOrNull() ?: return false
        val major = ((dev ushr 8) and 0xfff) or ((dev ushr 32) and 0xfffff000L)
        val minor = (dev and 0xff) or ((dev ushr 12) and 0xffffff00L)
        val majMin = "$major:$minor"
        return runCatching {
            File("/proc/$pid/mountinfo").useLines { lines ->
                lines.any { line ->
                    if (!line.contains(target)) return@any false
                    val f = line.split(' ')
                    f.getOrNull(4) == target && f.getOrNull(2) == majMin
                }
            }
        }.getOrDefault(false)
    }

    /** Resolves a Bluetooth APEX path across /apex/com.android.bt/ and /apex/com.android.btservices/. */
    fun resolveBtApexPath(path: String): String {
        if (!path.startsWith("/apex/com.android.bt/") || initView(path).isFile) return path
        val alt = path.replace("/apex/com.android.bt/", "/apex/com.android.btservices/")
        return if (initView(alt).isFile) alt else path
    }

    fun bindIn(pid: Int, source: String, target: String) {
        if (mountedIn(pid, target)) throw IOException("$target already has a mount; another module may be patching it")
        check("nsenter", "-t", pid.toString(), "-m", "--", "mount", "-o", "bind", source, target)
    }

    fun unmountIn(pid: Int, target: String) {
        if (mountedIn(pid, target)) check("nsenter", "-t", pid.toString(), "-m", "--", "umount", "-l", target)
    }

    /** Returns the `mnt:[inode]` identifier for [path] (e.g. `/proc/1/ns/mnt` or an open ns fd), or null. */
    fun mountNsId(path: String): String? =
        runCatching { Os.readlink(path) }.getOrNull()?.takeIf { it.startsWith("mnt:[") }

    /** Checks whether [target] appears as a mount point inside the mount namespace referenced by [nsFdPath]. */
    fun mountedInMountNs(nsFdPath: String, target: String): Boolean {
        val out = run("nsenter", "--mount=$nsFdPath", "--", "cat", "/proc/self/mountinfo", timeoutS = 5)
        if (out.code != 0) return false
        return out.text.lineSequence().any { line ->
            line.split(' ').getOrNull(4) == target
        }
    }

    /** Binds [source] over [target] inside a saved mount namespace fd if it still matches [expectedNsId]. */
    fun bindInMountNs(nsFdPath: String, expectedNsId: String, source: String, target: String) {
        val actual = mountNsId(nsFdPath)
        if (actual != expectedNsId) {
            throw IOException("mount namespace fd $nsFdPath changed ($actual != $expectedNsId)")
        }
        if (mountedInMountNs(nsFdPath, target)) {
            throw IOException("$target already has a mount in saved namespace $expectedNsId")
        }
        check("nsenter", "--mount=$nsFdPath", "--", "mount", "-o", "bind", source, target)
    }

    /** Lazily unmounts [target] inside a saved mount namespace fd if it still matches [expectedNsId]. */
    fun unmountInMountNs(nsFdPath: String, expectedNsId: String, target: String) {
        if (mountNsId(nsFdPath) != expectedNsId) return
        if (mountedInMountNs(nsFdPath, target)) {
            check("nsenter", "--mount=$nsFdPath", "--", "umount", "-l", target)
        }
    }

    fun mountedInInit(target: String) = mountedIn(1, target)
    fun bindInInit(source: String, target: String) = bindIn(1, source, target)
    fun unmountInInit(target: String) = unmountIn(1, target)

    /** PID whose mount namespace stands for [ns] (FeatureMount.INIT / ZYGOTE). */
    fun namespacePid(ns: String): Int = when (ns) {
        "init" -> 1
        "zygote" -> zygotePid() ?: throw IOException("zygote64 is not running")
        else -> throw IOException("unknown mount namespace '$ns'")
    }

    private val pidCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun processName(pid: Int): String? {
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

    /** Finds all PIDs whose argv[0] basename or comm matches [name], without forking pidof. */
    fun pidsOf(name: String): List<Int> {
        val out = ArrayList<Int>(4)
        val entries = File("/proc").list() ?: return out
        for (entry in entries) {
            val pid = entry.toIntOrNull() ?: continue
            if (processName(pid) == name) out.add(pid)
        }
        return out
    }

    /**
     * Fast cached lookup for a single long-lived process (e.g. system_server,
     * zygote64, com.android.bluetooth). Verifies the cached PID with 1-2 /proc
     * reads and only scans /proc when the process has restarted.
     */
    fun cachedPidOf(name: String, requiredParent: Int? = null): Int? {
        val key = if (requiredParent != null) "$name@$requiredParent" else name
        pidCache[key]?.let { pid ->
            if (processName(pid) == name && (requiredParent == null || parentPid(pid) == requiredParent)) {
                return pid
            }
            pidCache.remove(key, pid)
        }
        val found = pidsOf(name).firstOrNull { requiredParent == null || parentPid(it) == requiredParent }
        if (found != null) pidCache[key] = found
        return found
    }

    fun parentPid(pid: Int): Int? = runCatching {
        File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[1].toInt()
    }.getOrNull()

    /** The primary zygote64 (started by init; Zygisk helpers and app zygotes have other parents). */
    fun zygotePid(): Int? = cachedPidOf("zygote64", requiredParent = 1)

    /** The Bluetooth app process forked from zygote64. */
    fun bluetoothPid(): Int? {
        val z = zygotePid() ?: return null
        return cachedPidOf("com.android.bluetooth", requiredParent = z)
    }

    /**
     * Whether process [pid] maps [file] itself at [path]: the mapping's
     * device and inode are [file]'s, so a bind mount over [path] made after
     * the process loaded the original does not count.
     */
    private val SPACES_RE = Regex(" +")
    private val BT_STATE_RE = Regex("^ {2}State: +(\\S+)", RegexOption.MULTILINE)
    private val BT_CRASHES_RE = Regex("Bluetooth crashed (\\d+) time")

    fun mapsFile(pid: Int, path: String, file: File): Boolean = runCatching {
        val st = Os.stat(file.path)
        val major = ((st.st_dev ushr 8) and 0xfff) or ((st.st_dev ushr 32) and 0xfffff000L)
        val minor = (st.st_dev and 0xff) or ((st.st_dev ushr 12) and 0xffffff00L)
        File("/proc/$pid/maps").useLines { lines ->
            lines.any { l ->
                if (!l.endsWith(path)) return@any false
                val f = l.split(SPACES_RE)
                val dev = f.getOrNull(3)?.split(':') ?: return@any false
                dev.size == 2 && dev[0].toLong(16) == major && dev[1].toLong(16) == minor && f.getOrNull(4)?.toLongOrNull() == st.st_ino
            }
        }
    }.getOrDefault(false)

    fun maps(pid: Int, path: String): Boolean = runCatching {
        File("/proc/$pid/maps").useLines { lines -> lines.any { it.endsWith(path) } }
    }.getOrDefault(false)

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().toHex()
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    fun label(file: File): String =
        String(Os.getxattr(file.path, "security.selinux"), Charsets.US_ASCII).trimEnd('\u0000')

    fun servicePid(service: String): Int? =
        RootFiles.systemProperty("init.svc_debug_pid.$service").toIntOrNull()?.takeIf { it > 0 }

    /** Restarts an init service and waits for its new PID. */
    fun restartService(service: String, timeoutMs: Long = 20_000): Int {
        val old = servicePid(service)
        check("setprop", "ctl.restart", service)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            Thread.sleep(250)
            val pid = servicePid(service)
            if (pid != null && pid != old) return pid
        }
        throw IOException("$service did not restart within ${timeoutMs / 1000} s")
    }

    /** Why Bluetooth features cannot be brought live yet (boot not done, Bluetooth off), or null. */
    fun bluetoothNotReady(): String? = when {
        RootFiles.systemProperty("sys.boot_completed") != "1" -> "waiting for boot to complete"
        bluetoothState() != "ON" -> "turn Bluetooth on first"
        else -> null
    }

    /** "ON", "OFF", "BLE_ON", ... from bluetooth_manager. */
    fun bluetoothState(): String? =
        BT_STATE_RE.find(run("dumpsys", "bluetooth_manager").text)?.groupValues?.get(1)

    /** bluetooth_manager's "Bluetooth crashed N times" (killing the process counts too). */
    fun bluetoothCrashes(): Int? =
        BT_CRASHES_RE.find(run("dumpsys", "bluetooth_manager").text)?.groupValues?.get(1)?.toIntOrNull()

    /** Turns Bluetooth on or off and waits for the state; false on timeout. */
    fun setBluetooth(on: Boolean, timeoutMs: Long = 25_000): Boolean {
        run("cmd", "bluetooth_manager", if (on) "enable" else "disable")
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val st = bluetoothState()
            if (if (on) st == "ON" else st == "OFF" || st == "BLE_ON") return true
            Thread.sleep(500)
        }
        return false
    }

    fun elapsedMs(): Long = android.os.SystemClock.elapsedRealtime()
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
