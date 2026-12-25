// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import android.system.Os
import java.io.File

/** Small root-side file helpers. Callers run as root (helper / CLI). */
object RootFiles {
    const val AUDIO_GID = 1005 // AID_AUDIO
    const val AUDIO_DATA_LABEL = "u:object_r:vendor_audio_data_file:s0"

    /** Writes [text] to a temp file, applies owner/mode/label, then renames over [file]. */
    fun writeAtomic(file: File, text: String, mode: Int, gid: Int = 0, label: String? = null, sync: Boolean = true) {
        file.parentFile?.mkdirs()
        val pid = runCatching { Os.getpid() }.getOrDefault(0)
        val tmp = File(file.parentFile, ".${file.name}.$pid.${System.nanoTime()}.tmp")
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                if (sync) out.fd.sync()
            }
            Os.chown(tmp.path, 0, gid)
            Os.chmod(tmp.path, mode)
            if (label != null) setLabel(tmp, label)
            if (!tmp.renameTo(file)) throw java.io.IOException("rename failed: $file")
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun ensureDir(dir: File, mode: Int, gid: Int = 0, label: String? = null) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw java.io.IOException("mkdir failed: $dir")
        Os.chown(dir.path, 0, gid)
        Os.chmod(dir.path, mode)
        if (label != null) setLabel(dir, label)
    }

    private val setFileContextMethod by lazy {
        runCatching {
            Class.forName("android.os.SELinux")
                .getMethod("setFileContext", String::class.java, String::class.java)
        }.getOrNull()
    }

    private val sysPropGetMethod by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        }.getOrNull()
    }

    /** android.os.SELinux is hidden; fall back to chcon. */
    fun setLabel(file: File, label: String) {
        val ok = runCatching {
            setFileContextMethod?.invoke(null, file.path, label) as? Boolean
        }.getOrNull() == true
        if (!ok) {
            val p = ProcessBuilder("chcon", label, file.path).redirectErrorStream(true).start()
            runCatching { p.outputStream.close() }
            val out = p.inputStream.bufferedReader().use { it.readText().trim() }
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly()
                throw java.io.IOException("chcon $label ${file.path} timed out")
            }
            val rc = p.exitValue()
            if (rc != 0) {
                val detail = if (out.isNotEmpty()) ": $out" else ""
                throw java.io.IOException("chcon $label ${file.path} failed (exit $rc)$detail")
            }
        }
    }

    fun systemProperty(name: String): String = runCatching {
        sysPropGetMethod?.invoke(null, name) as? String
    }.getOrNull().orEmpty()
}
