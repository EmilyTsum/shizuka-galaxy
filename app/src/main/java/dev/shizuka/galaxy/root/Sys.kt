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

    fun run(vararg cmd: String, timeoutS: Long = 30): Out {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return Out(-1, "timeout: ${cmd.joinToString(" ")}")
        }
        return Out(p.exitValue(), text.trim())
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
        return File("/proc/$pid/mountinfo").readLines().any {
            val f = it.split(' ')
            f.getOrNull(4) == target && f.getOrNull(2) == majMin
        }
    }

    fun bindIn(pid: Int, source: String, target: String) {
        if (mountedIn(pid, target)) throw IOException("$target already has a mount; another module may be patching it")
        check("nsenter", "-t", pid.toString(), "-m", "--", "mount", "-o", "bind", source, target)
    }

    fun unmountIn(pid: Int, target: String) {
        if (mountedIn(pid, target)) check("nsenter", "-t", pid.toString(), "-m", "--", "umount", "-l", target)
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

    fun pidsOf(name: String): List<Int> =
        run("pidof", name).text.split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }

    fun parentPid(pid: Int): Int? = runCatching {
        File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[1].toInt()
    }.getOrNull()

    /** The primary zygote64 (started by init; Zygisk helpers and app zygotes have other parents). */
    fun zygotePid(): Int? = pidsOf("zygote64").firstOrNull { parentPid(it) == 1 }

    /** The Bluetooth app process forked from zygote64. */
    fun bluetoothPid(): Int? {
        val z = zygotePid() ?: return null
        return pidsOf("com.android.bluetooth").firstOrNull { parentPid(it) == z }
    }

    /**
     * Whether process [pid] maps [file] itself at [path]: the mapping's
     * device and inode are [file]'s, so a bind mount over [path] made after
     * the process loaded the original does not count.
     */
    fun mapsFile(pid: Int, path: String, file: File): Boolean = runCatching {
        val st = Os.stat(file.path)
        val major = ((st.st_dev ushr 8) and 0xfff) or ((st.st_dev ushr 32) and 0xfffff000L)
        val minor = (st.st_dev and 0xff) or ((st.st_dev ushr 12) and 0xffffff00L)
        File("/proc/$pid/maps").useLines { lines ->
            lines.any { l ->
                if (!l.endsWith(path)) return@any false
                val f = l.split(Regex(" +"))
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
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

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

    /** "ON", "OFF", "BLE_ON", ... from bluetooth_manager. */
    fun bluetoothState(): String? =
        Regex("^ {2}State: +(\\S+)", RegexOption.MULTILINE).find(run("dumpsys", "bluetooth_manager").text)?.groupValues?.get(1)

    /** bluetooth_manager's "Bluetooth crashed N times" (killing the process counts too). */
    fun bluetoothCrashes(): Int? =
        Regex("Bluetooth crashed (\\d+) time").find(run("dumpsys", "bluetooth_manager").text)?.groupValues?.get(1)?.toIntOrNull()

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
