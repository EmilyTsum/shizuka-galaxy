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

    fun mountedInInit(target: String): Boolean =
        File("/proc/1/mountinfo").readLines().any { it.split(' ').getOrNull(4) == target }

    fun bindInInit(source: String, target: String) {
        if (mountedInInit(target)) throw IOException("$target already has a mount; another module may be patching it")
        check("nsenter", "-t", "1", "-m", "--", "mount", "-o", "bind", source, target)
    }

    fun unmountInInit(target: String) {
        if (mountedInInit(target)) check("nsenter", "-t", "1", "-m", "--", "umount", "-l", target)
    }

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

    fun elapsedMs(): Long = android.os.SystemClock.elapsedRealtime()
}
