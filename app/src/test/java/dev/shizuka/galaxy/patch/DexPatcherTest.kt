// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.smali.Smali
import com.android.tools.smali.smali.SmaliOptions
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        val dex = DexPatcher.patch(ApkRewriter.read(stock, "classes.dex"), edits, kotlin.io.path.createTempDirectory().toFile())
        assertEquals("4724dff82f5220de94a87f4be98cc42b7e1a941722476f7f94bbfe704edc5b94", AppendPatcher.sha256(dex))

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

        // Semantic patcher must also patch and assemble all 8 classes cleanly on real stock Bluetooth.apk.
        val semanticDex = DexPatcher.patchSemantic(ApkRewriter.read(stock, "classes.dex"), kotlin.io.path.createTempDirectory().toFile())
        assertEquals("dex\n", String(semanticDex, 0, 4, Charsets.US_ASCII))

        // Verify Fast Pair setRemoteAlias guard is present in both profiled and semantic patched DEXes.
        val opcodes = Opcodes.forDexVersion(String(dex, 4, 3, Charsets.US_ASCII).toInt())
        val profiledBinder = DexBackedDexFile(opcodes, dex).classes.first { it.type == "Lcom/android/bluetooth/btservice/AdapterServiceBinder;" }
        val semanticBinder = DexBackedDexFile(opcodes, semanticDex).classes.first { it.type == "Lcom/android/bluetooth/btservice/AdapterServiceBinder;" }
        val profiledSmali = DexPatcher.disassemble(profiledBinder, opcodes.api)
        val semanticSmali = DexPatcher.disassemble(semanticBinder, opcodes.api)
        assertTrue(profiledSmali.contains("\"com.google.android.gms\""))
        assertTrue(profiledSmali.contains("Landroid/content/AttributionSource;->getPackageName()Ljava/lang/String;"))
        assertEquals(profiledSmali, semanticSmali)
    }

    @Test(expected = PatchException::class)
    fun lineEditsRejectNegativeDelete() {
        DexPatcher.applyLines("a\nb\n", listOf(DexPatcher.LineEdit(0, -1, "x\n")))
    }

    @Test(expected = PatchException::class)
    fun lineEditsRejectOverlappingRanges() {
        DexPatcher.applyLines(
            "a\nb\nc\nd\n",
            listOf(
                DexPatcher.LineEdit(1, 2, "X\n"),
                DexPatcher.LineEdit(2, 1, "Y\n"),
            ),
        )
    }

    @Test
    fun semanticPatchAdapterServiceBinderAssemblesCleanly() {
        val sample = """
            .class public Lcom/android/bluetooth/btservice/AdapterServiceBinder;
            .super Ljava/lang/Object;

            .method public setRemoteAlias(Landroid/bluetooth/BluetoothDevice;Ljava/lang/String;Landroid/content/AttributionSource;)I
                .locals 1

                const/4 v0, 0x1

                return v0
            .end method
        """.trimIndent() + "\n"

        val patched = SemanticDexPatcher.patchClass(
            "Lcom/android/bluetooth/btservice/AdapterServiceBinder;",
            sample,
        )
        assertTrue(patched.contains(".locals 2"))
        assertTrue(patched.contains("\"com.google.android.gms\""))
        assertTrue(patched.contains("Landroid/content/AttributionSource;->getPackageName()Ljava/lang/String;"))
        assertTrue(patched.contains("const/4 v0, 0x0"))

        val dir = kotlin.io.path.createTempDirectory().toFile()
        val smaliFile = File(dir, "AdapterServiceBinder.smali").apply { writeText(patched) }
        val dexOut = File(dir, "out.dex")
        try {
            val opts = SmaliOptions().apply { apiLevel = 29; outputDexFile = dexOut.path; jobs = 1 }
            assertTrue("smali failed to assemble patched AdapterServiceBinder", Smali.assemble(opts, listOf(smaliFile.path)))
            val assembled = DexBackedDexFile(Opcodes.forApi(29), dexOut.readBytes())
            assertEquals(1, assembled.classes.size)
        } finally {
            smaliFile.delete()
            dexOut.delete()
            dir.delete()
        }
    }

    @Test
    fun patchCleansUpTempSmaliFilesOnMidLoopFailure() {
        val sample = """
            .class public Ltest/Foo;
            .super Ljava/lang/Object;
        """.trimIndent() + "\n"
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val smaliFile = File(dir, "Foo.smali").apply { writeText(sample) }
        val dexFile = File(dir, "in.dex")
        val workDir = File(dir, "work")
        try {
            val opts = SmaliOptions().apply { apiLevel = 29; outputDexFile = dexFile.path; jobs = 1 }
            assertTrue(Smali.assemble(opts, listOf(smaliFile.path)))
            val dexBytes = dexFile.readBytes()
            val cls = DexBackedDexFile(Opcodes.forApi(29), dexBytes).classes.first()
            val text = DexPatcher.disassemble(cls, 29)
            val sha = AppendPatcher.sha256(text.toByteArray())
            val edits = listOf(
                DexPatcher.FileEdit("smali/test/Foo.smali", sha, sha, emptyList()),
                DexPatcher.FileEdit("smali/test/Missing.smali", "00", "00", emptyList()),
            )
            val err = runCatching { DexPatcher.patch(dexBytes, edits, workDir) }.exceptionOrNull()
            assertTrue("expected PatchException, got $err", err is PatchException)
            assertEquals(emptyList<String>(), workDir.list()?.toList() ?: emptyList<String>())
        } finally {
            smaliFile.delete()
            dexFile.delete()
            workDir.deleteRecursively()
            dir.delete()
        }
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
