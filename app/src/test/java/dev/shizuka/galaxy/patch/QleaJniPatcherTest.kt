// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

class QleaJniPatcherTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val profile = QleaProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/qlea.json").readText())
    private val stockDir = System.getenv("SHIZUKA_QLEA_STOCK_DIR")?.let(::File)

    /** Addresses the stub branches to outside itself, from native/qlea/samsung-dzif/btjni.ld. */
    private val linkerAnchors = setOf(
        0x56546cL, 0x565cb0L, 0x565e28L, 0x56e910L, 0x56eb3cL, 0x56eefcL, 0x52d63cL, 0x52d624L, 0x52d6f4L, 0xe62580L,
        0x411b08L, 0xea4000L, 0x56d1fcL, 0x56d300L, 0x527064L, 0x5272a8L, 0x5272dcL, 0x533570L, 0x57ae00L, 0x533520L,
        0xa283e4L, 0xdf51b8L,
    )

    private val cave get() = profile.jni.edits.single { e -> e.before.size >= 64 && e.before.all { it == 0.toByte() } }

    private fun words(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).let { bb -> LongArray(b.size / 4) { bb.getInt(it * 4).toLong() and 0xffffffffL } }

    @Test
    fun stubLeavesOnlyThroughTheLinkerAnchors() {
        val c = cave
        val external = words(c.after).withIndex().mapNotNull { (i, w) ->
            A64.target(w, c.offset + 4L * i)?.takeIf { it !in c.offset until c.offset + c.after.size }
        }.toSet()
        assertEquals(linkerAnchors, external)
    }

    @Test
    fun encodesPcRelativeInstructionsBothWays() {
        val pc = 0x100000L
        for ((w, to) in listOf(
            0x14000000L to 0x1234560L, 0x94000000L to 0x80000L, 0x54000001L to 0x100100L,
            0xb4000008L to 0xffff0L, 0x90000001L to 0x5ea4000L, 0x10000009L to 0x100040L, 0x37000008L to 0x100020L,
        )) {
            val e = A64.encode(w, pc, to)
            assertEquals("0x${w.toString(16)}", to, A64.target(e, pc))
            assertEquals(w and A64.pcRelMask(w)!!, e and A64.pcRelMask(w)!!)
        }
        assertNull(A64.target(0xd503201fL, pc))
    }

    @Test
    fun masksPageOffsetsAfterAdrp() {
        // adrp x1, page; ldr x1, [x1, #0xe90]; ldr x1, [x2, #0x10]
        val m = A64.masksOf(longArrayOf(0xf00049a1L, 0xf9474821L, 0xf9400841L))
        assertEquals(0x9f00001fL, m[0])
        assertEquals(0xffc003ffL, m[1])
        assertEquals(0xffffffffL, m[2])
    }

    /** Needs SHIZUKA_QLEA_STOCK_DIR with s25_libbluetooth_jni.so; skipped otherwise. */
    @Test
    fun reproducesTheProfiledPatchOnTheTemplateBuild() {
        val f = stockDir?.let { File(it, "s25_libbluetooth_jni.so") }
        assumeTrue("SHIZUKA_QLEA_STOCK_DIR not set", f?.isFile == true)
        val stock = f!!.readBytes()
        val a = QleaJniPatcher.analyze(stock, cave.after.size)
        assertEquals(cave.offset.toLong(), a.caveVa)
        for (w in QleaJniPatcher.WINDOWS) for (i in w.words.indices) assertEquals(w.templateVa + 4L * i, a.addresses[w.templateVa + 4L * i])
        val dyn = QleaJniPatcher.patch(stock, profile.jni)
        assertArrayEquals(profile.patchElf(profile.jni, stock), dyn)
        assertEquals(profile.jni.testedPatchedSha256, AppendPatcher.sha256(dyn))
    }

    /** A build where the hook sites moved: the stub follows the address map, internal references move with the cave. */
    @Test
    fun relocatesTheStubThroughTheAddressMap() {
        val f = stockDir?.let { File(it, "s25_libbluetooth_jni.so") }
        assumeTrue("SHIZUKA_QLEA_STOCK_DIR not set", f?.isFile == true)
        val stock = f!!.readBytes()
        val c = cave
        val stubWords = words(c.after)
        val out = QleaJniPatcher.patch(stock, profile.jni)
        val outWords = words(out.copyOfRange(c.offset, c.offset + c.after.size))
        for (i in stubWords.indices) {
            val t = A64.target(stubWords[i], c.offset + 4L * i) ?: continue
            assertEquals(t, A64.target(outWords[i], c.offset + 4L * i))
            // The same word moved 0x340 bytes on, pointing at the same place.
            val moved = A64.encode(stubWords[i], c.offset + 4L * i + 0x340, t)
            assertEquals(t, A64.target(moved, c.offset + 4L * i + 0x340))
        }
    }

    private fun refuses(bytes: ByteArray, expect: String) {
        try {
            QleaJniPatcher.patch(bytes, profile.jni)
            fail("patched a build that should not match")
        } catch (e: PatchException) {
            assertTrue(e.message, e.message!!.contains(expect))
        }
    }

    /** A build whose code differs at a hook (here: another register at the PAC codec check) is refused, not patched. */
    @Test
    fun refusesABuildWhoseHookSiteDiffers() {
        val f = stockDir?.let { File(it, "s25_libbluetooth_jni.so") }
        assumeTrue("SHIZUKA_QLEA_STOCK_DIR not set", f?.isFile == true)
        val bytes = f!!.readBytes()
        // 0x56e904: ldrb w8, [x20] -> ldrb w8, [x21]
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x39400288, bb.getInt(0x56e904))
        bb.putInt(0x56e904, 0x394002a8)
        refuses(bytes, "pac: 0 matches")
    }

    @Test
    fun refusesABuildWithoutRoomForTheStub() {
        val f = stockDir?.let { File(it, "s25_libbluetooth_jni.so") }
        assumeTrue("SHIZUKA_QLEA_STOCK_DIR not set", f?.isFile == true)
        val bytes = f!!.readBytes()
        bytes[cave.offset + 0x100] = 1
        refuses(bytes, "not empty")
    }

    @Test
    fun fallsBackToUniqueTextScanWhenSymbolRenamed() {
        val f = stockDir?.let { File(it, "s25_libbluetooth_jni.so") }
        assumeTrue("SHIZUKA_QLEA_STOCK_DIR not set", f?.isFile == true)
        val elf = Elf64(f!!.readBytes())
        val syms = SignatureMap.functionSymbols(elf)
        // Drop anonymous/lambda symbols (inject, codec_cfg) to simulate OTA symbol renaming.
        val stripped = syms - setOf(
            QleaJniPatcher.WINDOWS.single { it.name == "inject" }.function,
            QleaJniPatcher.WINDOWS.single { it.name == "codec_cfg" }.function,
        )
        val res = SignatureMap.match(elf, QleaJniPatcher.WINDOWS, stripped)
        assertEquals(0x57addcL, res.addresses[0x57addcL])
        assertEquals(0x586260L, res.addresses[0x586260L])
    }
}
