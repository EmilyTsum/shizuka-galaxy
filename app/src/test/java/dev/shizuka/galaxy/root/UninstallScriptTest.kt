// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * module/uninstall.sh puts back the properties that AptxFeature and
 * QleaFeature recorded, with the same rule as turning the feature off: only
 * a property that still holds the value Shizuka wrote. Runs the script with
 * `getprop` / `setprop` stand-ins backed by a file.
 */
class UninstallScriptTest {
    @get:Rule val tmp = TemporaryFolder()

    private val script = File("../module/uninstall.sh").takeIf { it.isFile } ?: File("module/uninstall.sh")

    private fun saved(name: String, existed: Boolean, before: String, written: String) =
        JSONObject().put("name", name).put("existed", existed).put("before", before).put("written", written)

    @Test
    fun restoresOnlyWhatShizukaStillOwns() {
        assumeTrue(File("/bin/sh").canExecute())
        val state = File(tmp.root, "state").apply { mkdirs() }
        val hal = File(tmp.root, "hal").apply { mkdirs() }
        val props = File(tmp.root, "props")
        val bin = File(tmp.root, "bin").apply { mkdirs() }

        // Device properties after the reboot that follows the module's removal.
        props.writeText(
            listOf(
                "persist.cap=sbc-aac-aptx_hd", // appended by aptx: restore the old list
                "persist.added=true", // did not exist before: clear it
                "persist.user=false", // changed since: leave it
                "persist.path=/a/b-x", // value with a slash (org.json may write \/)
                "bluetooth.profile.gmap.enabled=", // non-persist, gone after reboot
            ).joinToString("\n", postfix = "\n"),
        )
        File(bin, "getprop").writeText("#!/bin/sh\nsed -n \"s|^\$1=||p\" \"${props.path}\"\n")
        File(bin, "setprop").writeText(
            "#!/bin/sh\ngrep -v \"^\$1=\" \"${props.path}\" >\"${props.path}.new\"\n" +
                "echo \"\$1=\$2\" >>\"${props.path}.new\"\nmv \"${props.path}.new\" \"${props.path}\"\n",
        )
        File(bin, "log").writeText("#!/bin/sh\nexit 0\n")
        bin.listFiles()!!.forEach { it.setExecutable(true) }

        val aptx = JSONArray()
            .put(saved("persist.cap", true, "sbc-aac", "sbc-aac-aptx_hd"))
            .put(saved("persist.added", false, "", "true"))
            .put(saved("persist.user", true, "true", "true"))
            .put(saved("persist.path", true, "/a/b", "/a/b-x"))
        File(state, "aptx-properties.json").writeText(JSONObject().put("properties", aptx).toString(2) + "\n")
        File(state, "qlea-properties.json")
            .writeText(saved("bluetooth.profile.gmap.enabled", false, "", "true").toString(2) + "\n")
        File(hal, "quality_lock").writeText("0 0\n")

        val p = ProcessBuilder("/bin/sh", script.path).apply {
            environment()["PATH"] = "${bin.path}:/usr/bin:/bin"
            environment()["SHIZUKA_STATE_DIR"] = state.path
            environment()["SHIZUKA_HAL_DIR"] = hal.path
            environment()["SHIZUKA_UNINSTALL_NOW"] = "1"
            redirectErrorStream(true)
        }.start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(true, p.waitFor(30, TimeUnit.SECONDS))
        assertEquals(out, 0, p.exitValue())

        val after = props.readLines().filter { it.isNotEmpty() }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("sbc-aac", after["persist.cap"])
        assertEquals("", after["persist.added"])
        assertEquals("false", after["persist.user"])
        assertEquals("/a/b", after["persist.path"])
        assertEquals("", after["bluetooth.profile.gmap.enabled"])
        assertFalse(state.exists())
        assertFalse(hal.exists())
    }
}
