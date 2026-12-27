// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BinaryPatcherHardeningTest {
    private fun minimalElf(
        phoff: Long = 64L,
        shoff: Long = 0L,
        phnum: Int = 0,
        shnum: Int = 0,
        shstrndx: Int = 0,
        extraSize: Int = 0,
    ): ByteArray {
        val raw = ByteArray(64 + phnum * Elf64.PH_SIZE + shnum * Elf64.SH_SIZE + extraSize)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, 0x464c457f)
        raw[4] = 2 // ELFCLASS64
        raw[5] = 1 // ELFDATA2LSB
        b.putShort(16, Elf64.ET_DYN.toShort())
        b.putShort(18, Elf64.EM_AARCH64.toShort())
        b.putLong(0x20, phoff)
        b.putLong(0x28, shoff)
        b.putShort(0x36, Elf64.PH_SIZE.toShort())
        b.putShort(0x38, phnum.toShort())
        b.putShort(0x3a, Elf64.SH_SIZE.toShort())
        b.putShort(0x3c, shnum.toShort())
        b.putShort(0x3e, shstrndx.toShort())
        return raw
    }

    @Test(expected = PatchException::class)
    fun elf64RejectsNegativePhoff() {
        Elf64(minimalElf(phoff = -1L, phnum = 1))
    }

    @Test(expected = PatchException::class)
    fun elf64RejectsNegativeShoff() {
        Elf64(minimalElf(shoff = -8L, shnum = 1))
    }

    @Test(expected = PatchException::class)
    fun elf64RejectsOutOfBoundsShstrndx() {
        Elf64(minimalElf(phoff = 64L, shoff = 64L, phnum = 0, shnum = 1, shstrndx = 5))
    }

    @Test
    fun elf64CStringBoundsChecks() {
        val raw = minimalElf(extraSize = 4)
        raw[64] = 'a'.code.toByte()
        raw[65] = 'b'.code.toByte()
        raw[66] = 'c'.code.toByte()
        raw[67] = 'd'.code.toByte() // no NUL terminator before EOF
        val elf = Elf64(raw)

        assertTrue(runCatching { elf.cString(-1) }.exceptionOrNull() is PatchException)
        assertTrue(runCatching { elf.cString(raw.size.toLong()) }.exceptionOrNull() is PatchException)
        assertTrue(runCatching { elf.cString(64) }.exceptionOrNull() is PatchException)
    }

    @Test
    fun apkRewriterRejectsInvalidEocdCommentLength() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { z ->
            z.putNextEntry(ZipEntry("a.txt"))
            z.write("hello".toByteArray())
            z.closeEntry()
        }
        val validZip = baos.toByteArray()
        assertEquals(listOf("a.txt"), ApkRewriter.entries(validZip).map { it.name })

        // Append trailing bytes without updating EOCD comment length -> must fail.
        val corrupted = validZip + byteArrayOf(1, 2, 3, 4)
        assertTrue(runCatching { ApkRewriter.entries(corrupted) }.exceptionOrNull() is PatchException)
    }

    @Test
    fun apkRewriterReadTruncatedDeflateDoesNotHang() {
        val plain = "The quick brown fox jumps over the lazy dog. ".repeat(20).toByteArray()
        val comp = ByteArray(plain.size * 2)
        val def = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        def.setInput(plain)
        def.finish()
        val compLen = def.deflate(comp)
        def.end()
        // Truncate compressed stream to 4 bytes while claiming full uncompressed size.
        val truncated = comp.copyOf(4.coerceAtMost(compLen))

        val name = "t.bin".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        val local = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        local.putInt(0x04034b50).putShort(20).putShort(0).putShort(8).putInt(0)
            .putInt(0).putInt(truncated.size).putInt(plain.size)
            .putShort(name.size.toShort()).putShort(0)
        out.write(local.array())
        out.write(name)
        out.write(truncated)
        val cdOff = out.size()

        val cd = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
        cd.putInt(0x02014b50).putShort(20).putShort(20).putShort(0).putShort(8).putInt(0)
            .putInt(0).putInt(truncated.size).putInt(plain.size)
            .putShort(name.size.toShort()).putShort(0).putShort(0)
            .putShort(0).putShort(0).putInt(0).putInt(0)
        out.write(cd.array())
        out.write(name)
        val cdSize = out.size() - cdOff

        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        eocd.putInt(0x06054b50).putShort(0).putShort(0).putShort(1).putShort(1)
            .putInt(cdSize).putInt(cdOff).putShort(0)
        out.write(eocd.array())

        val err = runCatching { ApkRewriter.read(out.toByteArray(), "t.bin") }.exceptionOrNull()
        assertTrue("expected PatchException, got $err", err is PatchException)
        assertTrue(err!!.message!!.contains("short inflate"))
    }

    @Test
    fun aptxProfileTreatsJsonNullAsKotlinNull() {
        val json = """
            {
              "schema": 1,
              "backend": "test",
              "metadata_va": "0x200000",
              "targets": [
                {
                  "key": "hal",
                  "path": "/vendor/lib64/test.so",
                  "namespaces": ["init"],
                  "stock_sha256": "aa",
                  "tested_patched_sha256": null,
                  "payload": "p.elf",
                  "payload_sha256": "bb",
                  "edits": [],
                  "port": {
                    "windows": [],
                    "got": [],
                    "relocate": [{"what": null, "vaddr": "0x1000", "words": 4}]
                  }
                }
              ],
              "apk": {
                "path": "/apex/com.android.bt/app/Bluetooth/Bluetooth.apk",
                "namespaces": ["zygote"],
                "stock_sha256": "cc",
                "edits": "bluetooth-apk.json"
              },
              "properties": []
            }
        """.trimIndent()
        val p = AptxProfile.parse(json)
        assertNull(p.targets[0].testedPatchedSha256)
        assertEquals("lib table", p.targets[0].port!!.relocate[0].what)
    }

    private fun buildSimpleSo(includePtPhdr: Boolean, loadVaddr: Long, loadSize: Long = 0x1000L): ByteArray {
        val phnum = if (includePtPhdr) 2 else 1
        val raw = minimalElf(phoff = 64L, phnum = phnum, extraSize = 0x1000)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        var idx = 0
        fun putPhdr(type: Int, flags: Int, off: Long, vaddr: Long, filesz: Long, memsz: Long, align: Long) {
            val o = 64 + idx * Elf64.PH_SIZE
            b.putInt(o, type)
            b.putInt(o + 4, flags)
            b.putLong(o + 8, off)
            b.putLong(o + 16, vaddr)
            b.putLong(o + 24, vaddr)
            b.putLong(o + 32, filesz)
            b.putLong(o + 40, memsz)
            b.putLong(o + 48, align)
            idx++
        }
        if (includePtPhdr) {
            putPhdr(Elf64.PT_PHDR, 4, 64L, 64L, (phnum * Elf64.PH_SIZE).toLong(), (phnum * Elf64.PH_SIZE).toLong(), 8L)
        }
        putPhdr(Elf64.PT_LOAD, 5, 0L, loadVaddr, loadSize, loadSize, 0x4000L)
        return raw
    }

    @Test
    fun appendPatcherEnforcesPageCongruenceAndPtPhdr() {
        val stockWithPhdr = buildSimpleSo(includePtPhdr = true, loadVaddr = 0L)
        val stockWithoutPhdr = buildSimpleSo(includePtPhdr = false, loadVaddr = 0L)
        val alignedPayload = buildSimpleSo(includePtPhdr = false, loadVaddr = 0x28000L)
        val unalignedPayload = buildSimpleSo(includePtPhdr = false, loadVaddr = 0x29000L)

        fun target(stock: ByteArray, payload: ByteArray) = AppendTarget(
            key = "t",
            path = "/t.so",
            namespaces = listOf("init"),
            stockSha256 = AppendPatcher.sha256(stock),
            testedPatchedSha256 = null,
            payload = "p.elf",
            payloadSha256 = AppendPatcher.sha256(payload),
            edits = emptyList(),
        )

        // Unaligned metadataVa (not 16 KB aligned)
        val errMeta = runCatching {
            AppendPatcher.patch(stockWithPhdr, alignedPayload, target(stockWithPhdr, alignedPayload), 0x21000L)
        }.exceptionOrNull()
        assertTrue("expected PatchException for unaligned metadataVa, got $errMeta", errMeta is PatchException)

        // Missing PT_PHDR
        val errPhdr = runCatching {
            AppendPatcher.patch(stockWithoutPhdr, alignedPayload, target(stockWithoutPhdr, alignedPayload), 0x20000L)
        }.exceptionOrNull()
        assertTrue("expected PatchException for missing PT_PHDR, got $errPhdr", errPhdr is PatchException)

        // Unaligned payload segment
        val errSeg = runCatching {
            AppendPatcher.patch(stockWithPhdr, unalignedPayload, target(stockWithPhdr, unalignedPayload), 0x20000L)
        }.exceptionOrNull()
        assertTrue("expected PatchException for unaligned payload segment, got $errSeg", errSeg is PatchException)

        // Valid inputs succeed
        val res = AppendPatcher.patch(stockWithPhdr, alignedPayload, target(stockWithPhdr, alignedPayload), 0x20000L)
        assertTrue(res.bytes.size > stockWithPhdr.size)
    }

    private fun buildTwoLoadStock(align: Long): ByteArray {
        val raw = minimalElf(phoff = 64L, phnum = 3, extraSize = 0x2000 - 64 - 3 * Elf64.PH_SIZE)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        fun put(idx: Int, type: Int, flags: Int, off: Long, vaddr: Long, size: Long, align: Long) {
            val o = 64 + idx * Elf64.PH_SIZE
            b.putInt(o, type); b.putInt(o + 4, flags)
            b.putLong(o + 8, off); b.putLong(o + 16, vaddr); b.putLong(o + 24, vaddr)
            b.putLong(o + 32, size); b.putLong(o + 40, size); b.putLong(o + 48, align)
        }
        put(0, Elf64.PT_PHDR, 4, 64L, 64L, 3 * Elf64.PH_SIZE.toLong(), 8L)
        put(1, Elf64.PT_LOAD, 4, 0L, 0L, 0x1000L, align)
        put(2, Elf64.PT_LOAD, 6, 0x1000L, 0x1000L, 0x1000L, align)
        return raw
    }

    @Test
    fun appendPatcherAcceptsStockWhoseSegmentsOnlyOverlapWhenRoundedTo16Kb() {
        val payload = buildSimpleSo(includePtPhdr = false, loadVaddr = 0x28000L)
        fun target(stock: ByteArray) = AppendTarget(
            key = "t",
            path = "/t.so",
            namespaces = listOf("init"),
            stockSha256 = AppendPatcher.sha256(stock),
            testedPatchedSha256 = null,
            payload = "p.elf",
            payloadSha256 = AppendPatcher.sha256(payload),
            edits = emptyList(),
        )

        // 4 KB-aligned stock: the two LOADs are contiguous, not overlapping on the device's 4 KB pages.
        val fourK = buildTwoLoadStock(0x1000L)
        val ok = AppendPatcher.patch(fourK, payload, target(fourK), 0x20000L)
        assertTrue(ok.bytes.size > fourK.size)

        // 16 KB-aligned stock with both segments in the same 16 KB page is a real overlap and must fail.
        val sixteenK = buildTwoLoadStock(0x4000L)
        val err = runCatching { AppendPatcher.patch(sixteenK, payload, target(sixteenK), 0x20000L) }.exceptionOrNull()
        assertTrue("expected PatchException, got $err", err is PatchException)
    }
}
