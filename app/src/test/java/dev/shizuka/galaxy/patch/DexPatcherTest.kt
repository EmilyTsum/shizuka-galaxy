// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Patches the real DZIF Bluetooth.apk (SHIZUKA_STOCK_DIR; skipped otherwise).
 * DexPatcher itself checks every edited class against the reviewed before /
 * after hashes.
 */
class DexPatcherTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")

    @Test
    fun lineEditsMatchApktoolTool() {
        val text = "a\nb\nc\nd\n"
        val out = DexPatcher.applyLines(text, listOf(
            DexPatcher.LineEdit(1, 1, "B\n"),
            DexPatcher.LineEdit(3, 0, "x\ny\n"),
        ))
        assertEquals("a\nB\nc\nx\ny\nd\n", out)
    }

    @Test
    fun patchesStockApk() {
        val apkFile = System.getenv("SHIZUKA_STOCK_DIR")?.let { File(it, "Bluetooth.apk") }
        assumeTrue("SHIZUKA_STOCK_DIR not set", apkFile?.isFile == true)
        val stock = apkFile!!.readBytes()
        val edits = DexPatcher.parse(File(root, "profiles/samsung-sm-s931z-dzif/bluetooth-apk.json").readText())
        val dex = DexPatcher.patch(ApkRewriter.read(stock, "classes.dex"), edits, createTempDir())
        // Same libraries and inputs as the host check that compared all classes with the old apktool build.
        assertEquals("03a614f8d29abb11503b94517e4909eea547007f89c4832a629dbc7772fbbded", AppendPatcher.sha256(dex))

        val apk = ApkRewriter.rewrite(stock, mapOf("classes.dex" to dex))
        val before = unzip(stock)
        val after = unzip(apk)
        assertEquals(before.keys.toList(), after.keys.toList())
        for ((name, data) in before) {
            if (name == "classes.dex") assertArrayEquals(dex, after[name]) else assertArrayEquals(name, data, after[name])
        }
        // Stored entries are 4-byte aligned (zipalign 4).
        for (e in ApkRewriter.entries(apk).filter { it.method == 0 }) {
            val o = e.localOffset.toInt()
            val n = (apk[o + 26].toInt() and 0xff) or ((apk[o + 27].toInt() and 0xff) shl 8)
            val x = (apk[o + 28].toInt() and 0xff) or ((apk[o + 29].toInt() and 0xff) shl 8)
            assertEquals(e.name, 0, (o + 30 + n + x) % 4)
        }

        // Semantic patcher must also patch and assemble all 7 classes cleanly on real stock Bluetooth.apk.
        val semanticDex = DexPatcher.patchSemantic(ApkRewriter.read(stock, "classes.dex"), createTempDir())
        assertEquals("dex\n", String(semanticDex, 0, 4, Charsets.US_ASCII))
    }

    private fun unzip(b: ByteArray): LinkedHashMap<String, ByteArray> {
        val m = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(b)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                m[e.name] = z.readBytes()
            }
        }
        return m
    }
}
