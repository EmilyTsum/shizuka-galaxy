// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

/** One byte replacement inside a stock library, checked against the stock bytes first. */
class ByteEdit(val what: String, val vaddr: Long, val before: ByteArray, val after: ByteArray) {
    init {
        require(before.size == after.size && before.isNotEmpty()) { "$what: before/after sizes differ" }
    }
}

/** A stock library patched by [AppendPatcher] (one entry of aptx.json). */
data class AppendTarget(
    val key: String,
    val path: String,
    /** Mount namespaces the result is bound in: "init", "zygote". */
    val namespaces: List<String>,
    val stockSha256: String,
    /** The patched library that was tested on a device; the patch is "verified" when the output equals it. */
    val testedPatchedSha256: String?,
    val payload: String,
    val payloadSha256: String,
    val edits: List<ByteEdit>,
    /** How to move this target to another build of the library ([AptxPort]), or null. */
    val port: AptxPort.Spec? = null,
)

/**
 * Patches a stock library with byte edits and appends a payload linked at a
 * fixed address inside the library's address space (native/aptx):
 *
 *   [stock with edits][pad][16 KB page: new program header table][payload LOADs, each 16 KB aligned]
 *
 * The original segments keep their addresses; PT_PHDR moves to the new page,
 * which gets its own read-only PT_LOAD at [metadataVa]. Section headers are
 * left as they are.
 */
object AppendPatcher {
    private const val PAGE = 0x4000L

    class Result(val bytes: ByteArray, val sha256: String, val tested: Boolean)

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

    fun patch(
        stock: ByteArray,
        payload: ByteArray,
        target: AppendTarget,
        metadataVa: Long,
        checkStockSha: Boolean = true,
    ): Result {
        if (checkStockSha) {
            val stockSha = sha256(stock)
            require(stockSha == target.stockSha256) { "${target.path}: ${stockSha.take(16)}… is not the profiled build" }
        }
        val payloadSha = sha256(payload)
        require(payloadSha == target.payloadSha256) { "${target.payload}: payload ${payloadSha.take(16)}… does not match aptx.json" }
        val old = Elf64(stock)
        require(old.machine == Elf64.EM_AARCH64 && old.type == Elf64.ET_DYN) { "stock is not an AArch64 shared object" }

        val pl = Elf64(payload)
        require(pl.machine == Elf64.EM_AARCH64) { "payload is not AArch64" }
        require(pl.sections.none { (it.type == Elf64.SHT_RELA || it.type == Elf64.SHT_REL) && it.size > 0 }) {
            "payload has relocations"
        }
        require(metadataVa % PAGE == 0L) { "metadata page address 0x${metadataVa.toString(16)} is not 16 KB aligned" }
        require(old.phdrs.count { it.type == Elf64.PT_PHDR } == 1) { "stock needs one PT_PHDR" }
        val segs = pl.phdrs.filter { it.type == Elf64.PT_LOAD && it.memsz > 0 }
        require(segs.isNotEmpty() && segs.all { it.flags and 3 != 3 && it.vaddr > metadataVa + PAGE }) {
            "payload segments must be above the metadata page and not W+X"
        }
        require(segs.all { it.vaddr % PAGE == 0L }) {
            "payload segments must be 16 KB aligned"
        }
        val stockEnd = old.phdrs.filter { it.type == Elf64.PT_LOAD }.maxOf { it.vaddr + it.memsz }
        require(metadataVa >= stockEnd) { "metadata page overlaps the stock image" }

        val raw = stock.copyOf()
        val changed = HashSet<Int>()
        for (e in target.edits) {
            val off = old.fileOffset(e.vaddr, e.before.size)
            val load = old.phdrs.any {
                it.type == Elf64.PT_LOAD && e.vaddr >= it.vaddr && e.vaddr + e.before.size <= it.vaddr + it.filesz
            }
            require(load) { "${e.what}: 0x${e.vaddr.toString(16)} is not in a file-backed LOAD segment" }
            require(stock.copyOfRange(off, off + e.before.size).contentEquals(e.before)) {
                "${e.what}: stock bytes at 0x${e.vaddr.toString(16)} differ from the profile"
            }
            for (i in e.after.indices) {
                require(changed.add(off + i)) { "${e.what}: overlaps another edit" }
                raw[off + i] = e.after[i]
            }
        }

        val out = ByteArrayOutputStream(stock.size + 4 * 1024 * 1024).apply { write(raw) }
        fun padTo(n: Long) { while (out.size() < n) out.write(0) }
        val metaOff = align(stock.size.toLong(), PAGE)
        padTo(metaOff + PAGE)
        val count = old.phdrs.size + 1 + segs.size
        val tableSize = count.toLong() * Elf64.PH_SIZE
        require(tableSize <= PAGE) { "program header table too large" }

        val headers = old.phdrs.map { h ->
            if (h.type == Elf64.PT_PHDR) h.copy(offset = metaOff, vaddr = metadataVa, paddr = metadataVa, filesz = tableSize, memsz = tableSize)
            else h
        }.toMutableList()
        headers += Elf64.Phdr(Elf64.PT_LOAD, 4, metaOff, metadataVa, metadataVa, tableSize, tableSize, PAGE)
        for (s in segs) {
            padTo(align(out.size().toLong(), PAGE))
            val off = out.size().toLong()
            out.write(payload, s.offset.toInt(), s.filesz.toInt())
            headers += Elf64.Phdr(Elf64.PT_LOAD, s.flags, off, s.vaddr, s.vaddr, s.filesz, s.memsz, PAGE)
        }

        val result = out.toByteArray()
        val w = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
        headers.forEachIndexed { i, h ->
            val o = (metaOff + i * Elf64.PH_SIZE).toInt()
            w.putInt(o, h.type); w.putInt(o + 4, h.flags)
            w.putLong(o + 8, h.offset); w.putLong(o + 16, h.vaddr); w.putLong(o + 24, h.paddr)
            w.putLong(o + 32, h.filesz); w.putLong(o + 40, h.memsz); w.putLong(o + 48, h.align)
        }
        w.putLong(0x20, metaOff)
        w.putShort(0x38, count.toShort())

        validate(stock, result, changed, metaOff, target)
        val sha = sha256(result)
        return Result(result, sha, sha == target.testedPatchedSha256)
    }

    private fun validate(stock: ByteArray, raw: ByteArray, changed: Set<Int>, metaOff: Long, target: AppendTarget) {
        for (i in stock.indices) {
            if (stock[i] != raw[i]) {
                require(i in changed || i in 0x20 until 0x28 || i in 0x38 until 0x3a) { "unlisted change at 0x${i.toString(16)}" }
            }
        }
        val new = Elf64(raw)
        require(new.phoff == metaOff) { "program header table not moved" }
        val loads = new.phdrs.filter { it.type == Elf64.PT_LOAD }
        require(loads.all { it.flags and 3 != 3 }) { "writable and executable segment" }
        require(loads.all { it.filesz <= it.memsz && it.offset + it.filesz <= raw.size }) { "segment out of file" }
        val ranges = loads.map { it.vaddr / PAGE * PAGE to align(it.vaddr + it.memsz, PAGE) }.sortedBy { it.first }
        require(ranges.zipWithNext().all { (a, b) -> a.second <= b.first }) { "overlapping segments" }
        for (e in target.edits) {
            val off = new.fileOffset(e.vaddr, e.after.size)
            require(raw.copyOfRange(off, off + e.after.size).contentEquals(e.after)) { "${e.what} not applied" }
        }
    }

    private fun align(v: Long, a: Long): Long = (v + a - 1) / a * a
}
