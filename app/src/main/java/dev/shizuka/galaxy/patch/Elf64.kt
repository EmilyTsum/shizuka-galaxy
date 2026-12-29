// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.nio.ByteBuffer
import java.nio.ByteOrder

class PatchException(message: String) : Exception(message)

internal fun require(ok: Boolean, message: () -> String) {
    if (!ok) throw PatchException(message())
}

/** Minimal little-endian ELF64 reader: just what the patcher needs. */
class Elf64(val raw: ByteArray) {
    private val buf: ByteBuffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)

    data class Phdr(
        var type: Int, var flags: Int, var offset: Long, var vaddr: Long,
        var paddr: Long, var filesz: Long, var memsz: Long, var align: Long,
    ) {
        fun toArray() = longArrayOf(type.toLong(), flags.toLong(), offset, vaddr, paddr, filesz, memsz, align)
    }

    data class Shdr(
        val name: Int, val type: Int, val flags: Long, val addr: Long, val offset: Long,
        val size: Long, val link: Int, val info: Int, val addralign: Long, val entsize: Long,
    )

    data class Symbol(val name: String, val value: Long, val shndx: Int, val size: Long = 0, val info: Int = 0) {
        val isFunction get() = info and 0xf == STT_FUNC
    }
    data class Rela(val offset: Long, val sym: Int, val type: Int, val addend: Long)

    val machine: Int
    val type: Int
    val phoff: Long
    val shoff: Long
    val phnum: Int
    val shnum: Int
    val shstrndx: Int
    val phdrs: List<Phdr>
    val sections: List<Shdr>

    init {
        require(raw.size >= 64 && u32(0) == 0x464c457fL && raw[4].toInt() == 2 && raw[5].toInt() == 1) {
            "not a little-endian ELF64 file"
        }
        type = u16(16)
        machine = u16(18)
        phoff = u64(0x20)
        shoff = u64(0x28)
        require(u16(0x36) == PH_SIZE && u16(0x3a) == SH_SIZE) { "unexpected header entry sizes" }
        phnum = u16(0x38)
        shnum = u16(0x3c)
        shstrndx = u16(0x3e)
        require(phoff >= 0 && phoff <= raw.size && phnum.toLong() * PH_SIZE <= raw.size - phoff) {
            "truncated program headers"
        }
        require(shoff >= 0 && shoff <= raw.size && shnum.toLong() * SH_SIZE <= raw.size - shoff) {
            "truncated section headers"
        }
        require(shnum == 0 || shstrndx < shnum) { "invalid section header string table index $shstrndx" }
        phdrs = (0 until phnum).map { i ->
            val o = (phoff + i * PH_SIZE).toInt()
            Phdr(u32(o).toInt(), u32(o + 4).toInt(), u64(o + 8), u64(o + 16), u64(o + 24),
                u64(o + 32), u64(o + 40), u64(o + 48))
        }
        sections = (0 until shnum).map { i ->
            val o = (shoff + i * SH_SIZE).toInt()
            Shdr(u32(o).toInt(), u32(o + 4).toInt(), u64(o + 8), u64(o + 16), u64(o + 24),
                u64(o + 32), u32(o + 40).toInt(), u32(o + 44).toInt(), u64(o + 48), u64(o + 56))
        }
    }

    fun u16(o: Int): Int = buf.getShort(o).toInt() and 0xffff
    fun u32(o: Int): Long = buf.getInt(o).toLong() and 0xffffffffL
    fun u64(o: Int): Long = buf.getLong(o)

    fun sectionName(s: Shdr): String {
        require(shstrndx in sections.indices) { "invalid section header string table index $shstrndx" }
        val strtab = sections[shstrndx]
        val nameOff = s.name.toLong() and 0xffffffffL
        require(strtab.offset >= 0 && strtab.size >= 0 && strtab.offset <= raw.size && strtab.size <= raw.size - strtab.offset && nameOff < strtab.size) {
            "section name offset out of bounds"
        }
        return cString(strtab.offset + nameOff, (strtab.offset + strtab.size).toInt())
    }

    fun section(name: String): Shdr? = sections.firstOrNull { sectionName(it) == name }

    fun sectionData(s: Shdr): ByteArray {
        if (s.type == SHT_NOBITS) return ByteArray(0)
        require(s.offset >= 0 && s.size >= 0 && s.offset <= raw.size && s.size <= raw.size - s.offset) {
            "section data out of bounds (offset=0x${s.offset.toString(16)}, size=0x${s.size.toString(16)})"
        }
        return raw.copyOfRange(s.offset.toInt(), (s.offset + s.size).toInt())
    }

    fun cString(offset: Long, limit: Int = raw.size): String {
        require(offset >= 0 && offset < limit && limit <= raw.size) { "string offset $offset out of bounds" }
        var end = offset.toInt()
        while (end < limit && raw[end] != 0.toByte()) end++
        require(end < limit) { "unterminated string at offset $offset" }
        return String(raw, offset.toInt(), end - offset.toInt(), Charsets.US_ASCII)
    }

    fun symbols(table: Shdr): List<Symbol> {
        require(table.link in sections.indices) { "invalid symbol string table index ${table.link}" }
        require(table.offset >= 0 && table.size >= 0 && table.offset <= raw.size && table.size <= raw.size - table.offset) {
            "symbol table out of bounds"
        }
        val strtab = sections[table.link]
        require(strtab.offset >= 0 && strtab.size >= 0 && strtab.offset <= raw.size && strtab.size <= raw.size - strtab.offset) {
            "symbol string table out of bounds"
        }
        val strEnd = (strtab.offset + strtab.size).toInt()
        return (0 until (table.size / SYM_SIZE).toInt()).map { i ->
            val o = (table.offset + i.toLong() * SYM_SIZE).toInt()
            val nameOff = u32(o)
            require(nameOff < strtab.size) { "symbol name offset out of bounds" }
            Symbol(cString(strtab.offset + nameOff, strEnd), u64(o + 8), u16(o + 6), u64(o + 16), raw[o + 4].toInt() and 0xff)
        }
    }

    fun relas(table: Shdr): List<Rela> {
        require(table.offset >= 0 && table.size >= 0 && table.offset <= raw.size && table.size <= raw.size - table.offset) {
            "relocation table out of bounds"
        }
        return (0 until (table.size / RELA_SIZE).toInt()).map { i ->
            val o = (table.offset + i.toLong() * RELA_SIZE).toInt()
            val info = u64(o + 8)
            Rela(u64(o), (info ushr 32).toInt(), (info and 0xffffffffL).toInt(), u64(o + 16))
        }
    }

    /** File offset of [size] bytes at [vaddr]; must lie in exactly one file-backed PT_LOAD. */
    fun fileOffset(vaddr: Long, size: Int): Int {
        require(size >= 0) { "negative size $size" }
        val hits = phdrs.filter {
            it.type == PT_LOAD && it.filesz >= size && it.vaddr <= vaddr && (vaddr - it.vaddr) <= it.filesz - size
        }
        require(hits.size == 1) { "address 0x${vaddr.toString(16)} is not in exactly one file-backed segment" }
        val seg = hits[0]
        val off = seg.offset + (vaddr - seg.vaddr)
        require(seg.offset >= 0 && off >= 0 && off <= raw.size && size <= raw.size - off) {
            "file offset 0x${off.toString(16)} (size $size) out of bounds"
        }
        return off.toInt()
    }

    companion object {
        const val PH_SIZE = 56
        const val SH_SIZE = 64
        const val SYM_SIZE = 24
        const val RELA_SIZE = 24
        const val PT_LOAD = 1
        const val PT_PHDR = 6
        const val SHT_PROGBITS = 1
        const val SHT_NOBITS = 8
        const val SHT_RELA = 4
        const val SHT_REL = 9
        const val EM_AARCH64 = 183
        const val STT_FUNC = 2
        const val ET_DYN = 3

        /** Page size the image's segments are aligned for: the largest PT_LOAD p_align, clamped to 4–16 KB. */
        fun loadPage(phdrs: List<Phdr>): Long =
            phdrs.filter { it.type == PT_LOAD }.maxOfOrNull { it.align }?.coerceIn(0x1000L, 0x4000L) ?: 0x1000L

        /** Parses [raw] and validates all PT_LOAD segments (no W+X, in-file bounds, non-overlapping). */
        fun validateLoads(raw: ByteArray, page: Long = 0x1000L): Elf64 {
            val elf = Elf64(raw)
            val loads = elf.phdrs.filter { it.type == PT_LOAD }
            require(loads.isNotEmpty()) { "no PT_LOAD segments" }
            require(loads.all { it.flags and 3 != 3 }) { "writable and executable segment" }
            require(loads.all {
                it.offset >= 0 && it.filesz >= 0 && it.memsz >= it.filesz &&
                    it.offset <= raw.size && it.filesz <= raw.size - it.offset
            }) { "segment out of file" }
            require(loads.all { it.vaddr >= 0 && it.memsz <= Long.MAX_VALUE - page - it.vaddr }) { "segment vaddr overflow" }
            val ranges = loads.map {
                (it.vaddr / page) * page to ((it.vaddr + it.memsz + page - 1) / page) * page
            }.sortedBy { it.first }
            require(ranges.zipWithNext().all { (a, b) -> a.second <= b.first }) { "overlapping segments" }
            return elf
        }
    }
}
