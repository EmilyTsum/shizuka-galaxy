// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Needs tools/build-aptx.sh to have run; the tests on stock files also need
 * SHIZUKA_STOCK_DIR with the DZIF libbluetooth_jni.so and
 * libsehbluetooth_audio_session_aidl.so, and are skipped otherwise.
 */
class AptxPortTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val native = File(root, "build/native")
    private lateinit var profile: AptxProfile
    private val stockDir = System.getenv("SHIZUKA_STOCK_DIR")?.let(::File)

    @Before
    fun load() {
        assumeTrue("run tools/build-aptx.sh first", File(native, "aptx.json").isFile)
        profile = AptxProfile.parse(File(native, "aptx.json").readText())
    }

    private fun payload(t: AppendTarget): ByteArray {
        val f = File(native, t.payload)
        assumeTrue("missing ${t.payload}; run tools/build-aptx.sh first", f.isFile)
        return f.readBytes()
    }

    private fun stock(t: AppendTarget): ByteArray {
        val f = stockDir?.let { File(it, t.path.substringAfterLast('/')) }
        assumeTrue("SHIZUKA_STOCK_DIR not set", f?.isFile == true)
        return f!!.readBytes()
    }

    /** The payload reaches the library only through the ranges AptxPort rewrites and the address table. */
    @Test
    fun payloadLeavesOnlyThroughTheRelocatedStubs() {
        for (t in profile.targets) {
            val pl = Elf64(payload(t))
            val spec = t.port!!
            val stubs = spec.relocate.map { it.vaddr until it.vaddr + 4L * it.words }
            val functions = pl.symbols(pl.section(".symtab")!!).filter { it.isFunction && it.size > 0 }
            assertTrue(functions.size >= 40)
            for (f in functions) {
                for (va in f.value until f.value + f.size step 4) {
                    val to = A64.target(pl.u32(pl.fileOffset(va, 4)), va) ?: continue
                    if (to >= profile.metadataVa) continue
                    assertTrue("${t.key} ${f.name}+0x${(va - f.value).toString(16)} reaches 0x${to.toString(16)}", stubs.any { va in it })
                }
            }
            val lib = spec.libTable
            if (t.key == "jni") {
                // S25 has 14 entries; the AOSP Fold8 profile appends active_peer_codec/bta_av_co.
                assertTrue(lib!!.words == 14 || lib.words == 16)
                assertEquals(0xea65e0L, pl.u64(pl.fileOffset(lib.vaddr + 8L * 13, 8)))
                if (lib.words == 16) {
                    assertEquals(0x64a204L, pl.u64(pl.fileOffset(lib.vaddr + 8L * 14, 8)))
                    assertEquals(0xf14388L, pl.u64(pl.fileOffset(lib.vaddr + 8L * 15, 8)))
                }
            } else {
                assertEquals(null, lib)
            }
        }
    }

    @Test
    fun portsTheTemplateToItself() {
        for (t in profile.targets) {
            val stock = stock(t)
            val m = AptxPort.addresses(Elf64(stock), t.port!!)
            for ((from, to) in m.addresses) assertEquals("${t.key} 0x${from.toString(16)}", from, to)
            val p = AptxPort.port(stock, payload(t), t, profile.metadataVa)
            assertArrayEquals(payload(t), p.payload)
            assertEquals(t.edits.size, p.target.edits.size)
            for ((a, b) in t.edits.zip(p.target.edits)) {
                assertEquals(a.what, a.vaddr, b.vaddr)
                assertArrayEquals(a.what, a.before, b.before)
                assertArrayEquals(a.what, a.after, b.after)
            }
            val profiled = AppendPatcher.patch(stock, payload(t), t, profile.metadataVa)
            val ported = AptxPort.patch(stock, payload(t), t, profile.metadataVa)
            assertEquals(t.key, profiled.sha256, ported.sha256)
            assertEquals(t.key, profiled.tested, ported.tested)
        }
    }

    /** With QLEA on, aptX is the second layer on libbluetooth_jni.so: the port must see through the QLEA edits. */
    @Test
    fun portsOnTopOfTheQleaLayer() {
        val t = profile.targets.first { it.key == "jni" }
        val q = QleaProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/qlea.json").readText())
        val stockBytes = stock(t)
        val layered = if (AppendPatcher.sha256(stockBytes) == q.jni.stockSha256) {
            q.patchElf(q.jni, stockBytes)
        } else {
            QleaJniPatcher.patch(stockBytes, q.jni)
        }
        val p = AptxPort.port(layered, payload(t), t, profile.metadataVa)
        for ((a, b) in t.edits.zip(p.target.edits)) {
            assertEquals(a.what, a.vaddr, b.vaddr)
            assertArrayEquals(a.what, a.after, b.after)
        }
        assertArrayEquals(
            AppendPatcher.patch(layered, payload(t), t, profile.metadataVa, checkStockSha = false).bytes,
            AppendPatcher.patch(layered, p.payload, p.target, profile.metadataVa, checkStockSha = false).bytes,
        )
    }

    private fun refuses(t: AppendTarget, bytes: ByteArray, expect: String) {
        try {
            AptxPort.port(bytes, payload(t), t, profile.metadataVa)
            fail("ported a build that should not match")
        } catch (e: PatchException) {
            assertTrue(e.message, e.message!!.contains(expect))
        }
    }

    /** A build whose hook's first two instructions differ is refused: the trampoline runs them verbatim. */
    @Test
    fun refusesABuildWhoseHookedFunctionDiffers() {
        val t = profile.targets.first { it.key == "jni" }
        val bytes = stock(t)
        val w = t.port!!.windows.first { it.name == "hook equal" }
        val i = 1 // second instruction (+4)
        val bit = w.masks[i] and -w.masks[i]
        val elf = Elf64(bytes)
        val off = elf.fileOffset(w.templateVa + 4L * i, 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(off, (elf.u32(off) xor bit).toInt())
        refuses(t, bytes, "hook equal: 0 matches")
    }

    /** The HAL: a build where the hooked entry's first two instructions changed is refused. */
    @Test
    fun refusesAHalWhoseHookDiffers() {
        val t = profile.targets.first { it.key == "hal" }
        val bytes = stock(t)
        val w = t.port!!.windows.first { it.name.startsWith("hook ") }
        val i = 1 // second instruction (+4)
        val bit = w.masks[i] and -w.masks[i]
        val elf = Elf64(bytes)
        val off = elf.fileOffset(w.templateVa + 4L * i, 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(off, (elf.u32(off) xor bit).toInt())
        refuses(t, bytes, "${w.name}: 0 matches")
    }

    /** Interior patch/dispatch windows stay exact-match: a build differing there is refused. */
    @Test
    fun refusesABuildWhosePatchOrDispatchWindowDiffers() {
        val t = profile.targets.first { it.key == "jni" }
        val strict = t.port!!.windows.filter {
            (it.name.startsWith("patch ") || it.name.startsWith("dispatch ")) &&
                it.entryMode == SignatureMap.EntryMode.NONE
        }
        assertTrue("no patch/dispatch windows", strict.isNotEmpty())
        for (w in strict) {
            val bytes = stock(t)
            val bit = w.masks[0] and -w.masks[0]
            val elf = Elf64(bytes)
            val off = elf.fileOffset(w.templateVa, 4)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(off, (elf.u32(off) xor bit).toInt())
            refuses(t, bytes, "${w.name}: 0 matches")
        }
    }

    /** An interior change outside a hook's first two instructions ports through the symbol fallback. */
    @Test
    fun portsABuildWhoseHookedFunctionInteriorDiffers() {
        val t = profile.targets.first { target -> target.port!!.windows.any { it.name == "hook ll_selectable" } }
        val bytes = stock(t)
        val w = t.port!!.windows.first { it.name == "hook ll_selectable" }
        assertEquals(SignatureMap.EntryMode.HOOK, w.entryMode)
        val i = 11 // mov w9, #imm (log line number)
        val bit = 1L shl 5 // low immediate bit, compared by the window mask
        val elf = Elf64(bytes)
        val off = elf.fileOffset(w.templateVa + 4L * i, 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(off, (elf.u32(off) xor bit).toInt())

        val m = AptxPort.addresses(elf, t.port!!)
        val start = m.addresses.getValue(w.templateVa)
        assertEquals(start + 4, m.addresses[w.templateVa + 4])
        assertEquals(start + 8, m.addresses[w.templateVa + 8])
        assertTrue(w.templateVa in m.covered)
        assertTrue(w.templateVa + 4 in m.covered)
        assertTrue(w.templateVa + 8 !in m.covered)
        assertTrue(w.templateVa + 4L * i !in m.addresses)
        assertTrue(w.templateVa + 4L * i !in m.covered)

        val ported = AptxPort.port(bytes, payload(t), t, profile.metadataVa)
        assertEquals(t.edits.size, ported.target.edits.size)
        val hookEdit = ported.target.edits.single { it.what == "hook ll_selectable" }
        assertEquals(start, hookEdit.vaddr)
        assertArrayEquals(t.edits.single { it.what == "hook ll_selectable" }.before, hookEdit.before)
        val patched = AppendPatcher.patch(bytes, ported.payload, ported.target, profile.metadataVa)
        assertTrue(patched.bytes.size > bytes.size)
    }

    /** Without the GOT slot the payload frees through, nothing is patched. */
    @Test
    fun refusesABuildWithoutTheGotSlot() {
        val t = profile.targets.first { it.key == "jni" }
        val spec = t.port!!
        val bad = t.copy(port = AptxPort.Spec(spec.windows, spec.got.map { AptxPort.GotSlot(it.name, it.symbol + "_gone", it.vaddr) }, spec.relocate, spec.libTable))
        refuses(bad, stock(t), "GOT slot of free_gone: 0 found")
    }
}
