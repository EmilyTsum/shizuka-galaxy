// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

/** Device constants for one libar-gsl.so build (profiled or dynamically analyzed by [GslAnalyzer]). */
data class GslProfile(
    val stockSha256: String,
    /** Return address of the `bl acdb_ioctl` that fills a graph's SPF data. */
    val spfFillReturnRva: Long,
    /** Subgraph that holds the encoder IMCL link. */
    val encoderSg: Long,
    /** Offset of the GPR source port in the graph object held in [graphRegister] at the fill call. */
    val graphPortOffset: Long,
    /** Callee-saved register (19..28, default 28 = x28) holding `struct gsl_graph *` at the fill call. */
    val graphRegister: Int = 28,
    /** Send the quality SET_CFG after graph open instead of waiting for an encoder INIT SET_CFG. */
    val triggerOpen: Boolean = false,
    /** Record graph open in the hook state so the helper applies the level live via AGM. */
    val notifyOpen: Boolean = false,
)

/**
 * Appends the quality lock payload (native/qlock) to libar-gsl.so and points
 * four PLT entries at it. Every original byte stays in place except four PLT
 * branches and the ELF header's program/section table fields; the program
 * header table moves to a new read-only segment so it can grow.
 */
object GslPatcher {
    private const val PAGE = 0x4000L
    private const val MAX_PAYLOAD_SEGMENT = 8L * 1024 * 1024
    private const val BR_X17 = 0xd61f0220L

    /** PLT symbol -> payload gateway. */
    val HOOKS = linkedMapOf(
        "acdb_ioctl" to "shz_acdb_gateway",
        "gsl_send_spf_cmd_wait_for_basic_rsp" to "shz_basic_gateway",
        "__gpr_cmd_async_send" to "shz_send_gateway",
        "gsl_signal_set" to "shz_signal_gateway",
    )
    private const val GOT_ALLOC = "__gpr_cmd_alloc_ext"
    private const val GOT_FREE = "__gpr_cmd_free"

    data class Edit(val name: String, val rva: Long, val target: Long, val fileOffset: Int)

    data class Report(
        val stockSha256: String,
        val payloadSha256: String,
        val patchedSha256: String,
        val payloadDelta: Long,
        val stateRva: Long,
        val profileRva: Long,
        val gotAllocRva: Long,
        val gotFreeRva: Long,
        val edits: List<Edit>,
    )

    class Result(val bytes: ByteArray, val report: Report)

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

    fun patch(stock: ByteArray, payload: ByteArray, profile: GslProfile): Result {
        val stockSha = sha256(stock)
        require(stockSha == profile.stockSha256) { "libar-gsl.so $stockSha is not the profiled build" }
        val old = Elf64(stock)
        require(old.machine == Elf64.EM_AARCH64 && old.type == Elf64.ET_DYN) { "stock is not an AArch64 shared object" }
        val stockPage = Elf64.loadPage(old.phdrs)

        // Payload: exactly RX + RW, position independent, no relocations.
        val pl = Elf64(payload)
        require(pl.machine == Elf64.EM_AARCH64) { "payload is not AArch64" }
        val segs = pl.phdrs.filter { it.type == Elf64.PT_LOAD && it.memsz > 0 }
        require(segs.size == 2 && segs[0].flags == 5 && segs[1].flags == 6) { "payload must have RX then RW segments" }
        require(segs[0].filesz == segs[0].memsz) { "payload RX segment must not have BSS" }
        require(segs.all {
            it.vaddr % PAGE == 0L && it.offset >= 0 && it.filesz >= 0 && it.filesz <= it.memsz &&
                it.memsz <= MAX_PAYLOAD_SEGMENT && it.offset <= payload.size && it.filesz <= payload.size - it.offset
        }) {
            "payload segment alignment or size"
        }
        require(pl.sections.none { (it.type == Elf64.SHT_RELA || it.type == Elf64.SHT_REL) && it.size > 0 }) {
            "payload has relocations"
        }
        val symtab = pl.section(".symtab") ?: throw PatchException("payload has no symbol table")
        val psyms = pl.symbols(symtab).associateBy { it.name }
        fun psym(name: String) = psyms[name]?.value ?: throw PatchException("payload lacks $name")

        // Layout: [stock][pad][PH table page][payload RX][payload RW]
        val stockLoads = old.phdrs.filter { it.type == Elf64.PT_LOAD }
        require(stockLoads.isNotEmpty()) { "stock has no PT_LOAD segments" }
        val metaRva = align(stockLoads.maxOf { it.vaddr + it.memsz }, PAGE)
        val delta = metaRva + PAGE - segs[0].vaddr
        val headers = old.phdrs.map { it.copy() }.toMutableList()
        val metaOff = align(stock.size.toLong(), PAGE)
        val count = headers.size + 3
        val tableSize = count.toLong() * Elf64.PH_SIZE
        require(tableSize <= PAGE) { "program header table too large" }
        val phdrIndex = headers.indexOfFirst { it.type == Elf64.PT_PHDR }
        require(phdrIndex >= 0 && headers.count { it.type == Elf64.PT_PHDR } == 1) { "stock needs one PT_PHDR" }
        headers[phdrIndex] = Elf64.Phdr(Elf64.PT_PHDR, 4, metaOff, metaRva, metaRva, tableSize, tableSize, 8)
        headers += Elf64.Phdr(Elf64.PT_LOAD, 4, metaOff, metaRva, metaRva, tableSize, tableSize, PAGE)

        val out = Growable(stock)
        out.padTo(metaOff + PAGE)
        val segOffsets = segs.map { s ->
            out.padTo(align(out.size.toLong(), PAGE))
            val off = out.size.toLong()
            out.append(payload, s.offset.toInt(), s.filesz.toInt())
            headers += Elf64.Phdr(Elf64.PT_LOAD, s.flags, off, s.vaddr + delta, s.vaddr + delta, s.filesz, s.memsz, PAGE)
            off
        }

        // Section headers: originals plus three named views of the new segments.
        require(old.shstrndx in old.sections.indices) { "stock has invalid shstrndx ${old.shstrndx}" }
        val names = ByteArrayOutputStream().apply { write(old.sectionData(old.sections[old.shstrndx])) }
        fun addName(n: String): Int = names.size().also { names.write((n + "\u0000").toByteArray(Charsets.US_ASCII)) }
        val extra = mutableListOf<LongArray>()
        extra += longArrayOf(addName(".shizuka.phdr").toLong(), 1, 2, metaRva, metaOff, tableSize, 0, 0, 8, 0)
        segs.forEachIndexed { i, s ->
            val flags = (if (s.flags and 2 != 0) 1L else 0L) or 2L or (if (s.flags and 1 != 0) 4L else 0L)
            val isProgbits = s.filesz > 0
            extra += longArrayOf(
                addName(if (i == 0) ".shizuka.text" else ".shizuka.data").toLong(),
                if (isProgbits) 1 else 8, flags, s.vaddr + delta, segOffsets[i],
                if (isProgbits) s.filesz else s.memsz, 0, 0, 64, 0,
            )
        }
        out.padTo(align(out.size.toLong(), 8))
        val stringOff = out.size.toLong()
        val nameBytes = names.toByteArray()
        out.append(nameBytes, 0, nameBytes.size)
        out.padTo(align(out.size.toLong(), 8))
        val shoff = out.size.toLong()
        val shTable = ByteBuffer.allocate((old.shnum + extra.size) * Elf64.SH_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        old.sections.forEachIndexed { i, s ->
            val off = if (i == old.shstrndx) stringOff else s.offset
            val size = if (i == old.shstrndx) nameBytes.size.toLong() else s.size
            putShdr(shTable, longArrayOf(s.name.toLong(), s.type.toLong(), s.flags, s.addr, off, size,
                s.link.toLong(), s.info.toLong(), s.addralign, s.entsize))
        }
        extra.forEach { putShdr(shTable, it) }
        out.append(shTable.array(), 0, shTable.capacity())

        val raw = out.toByteArray()
        val w = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        require(count <= 0xffff && old.shnum + extra.size <= 0xffff) { "ELF header table count overflow" }
        headers.forEachIndexed { i, h ->
            val o = offInt(metaOff + i.toLong() * Elf64.PH_SIZE, "phdr offset")
            w.putInt(o, h.type); w.putInt(o + 4, h.flags)
            w.putLong(o + 8, h.offset); w.putLong(o + 16, h.vaddr); w.putLong(o + 24, h.paddr)
            w.putLong(o + 32, h.filesz); w.putLong(o + 40, h.memsz); w.putLong(o + 48, h.align)
        }
        w.putLong(0x20, metaOff)
        w.putLong(0x28, shoff)
        w.putShort(0x38, count.toShort())
        w.putShort(0x3c, (old.shnum + extra.size).toShort())

        // PLT: each hooked entry is [optional bti c] adrp x16 / ldr x17,[x16,#got] / add / br x17 (16 or 24 B stride).
        val rela = old.section(".rela.plt") ?: throw PatchException("stock has no .rela.plt")
        val plt = old.section(".plt") ?: throw PatchException("stock has no .plt")
        require(plt.size >= 32) { "stock .plt is too small" }
        require(rela.link in old.sections.indices) { "stock .rela.plt has invalid symbol table link" }
        val relas = old.relas(rela)
        val stride = if (relas.isNotEmpty()) ((plt.size - 32) / relas.size).takeIf { it == 16L || it == 24L } ?: 24L else 24L
        val dynsym = old.symbols(old.sections[rela.link])
        val gotByName = mutableMapOf<String, Long>()
        val pltByName = mutableMapOf<String, Long>()
        val edits = mutableListOf<Edit>()
        relas.forEachIndexed { i, r ->
            require(r.sym in dynsym.indices) { "stock .rela.plt[$i] has out-of-bounds symbol index ${r.sym}" }
            val name = dynsym[r.sym].name
            gotByName[name] = r.offset
            if (name !in HOOKS && name != GOT_ALLOC && name != GOT_FREE) return@forEachIndexed
            val entry = plt.addr + 32 + i * stride
            val bodyStart = if (old.u32(old.fileOffset(entry, 4)) == 0xd503245fL) entry + 4 else entry
            require(pltGot(old, bodyStart) == r.offset) { "PLT entry for $name does not load its GOT slot" }
            pltByName[name] = entry
            val gateway = HOOKS[name] ?: return@forEachIndexed
            val brAddr = bodyStart + 12
            val off = old.fileOffset(brAddr, 4)
            require(old.u32(off) == BR_X17) { "PLT entry for $name does not end in br x17" }
            val target = psym(gateway) + delta
            w.putInt(off, branch(brAddr, target).toInt())
            edits += Edit(name, brAddr, target, off)
        }
        require(edits.size == HOOKS.size) { "missing PLT imports: ${HOOKS.keys - edits.map { it.name }.toSet()}" }
        val gotAlloc = gotByName[GOT_ALLOC] ?: throw PatchException("stock does not import $GOT_ALLOC")
        val gotFree = gotByName[GOT_FREE] ?: throw PatchException("stock does not import $GOT_FREE")

        // The profiled call site must be a bl to acdb_ioctl@plt.
        val callAddr = profile.spfFillReturnRva - 4
        val call = old.u32(old.fileOffset(callAddr, 4))
        require(blTarget(callAddr, call) == pltByName["acdb_ioctl"]) {
            "0x${callAddr.toString(16)} is not a call to acdb_ioctl"
        }

        // Adapt `mov x7, x28` in shz_acdb_gateway when another build keeps `struct gsl_graph *` in a different x19..x28.
        if (profile.graphRegister != 28) {
            require(profile.graphRegister in 19..28) { "unsupported graph register x${profile.graphRegister}" }
            val gwSym = psym("shz_acdb_gateway")
            require(gwSym >= segs[0].vaddr && gwSym + 16 <= segs[0].vaddr + segs[0].filesz) {
                "shz_acdb_gateway is outside payload RX segment"
            }
            val movOff = offInt(segOffsets[0] + gwSym - segs[0].vaddr + 12, "shz_acdb_gateway offset")
            require(w.getInt(movOff).toLong() and 0xffffffffL == 0xaa1c03e7L) {
                "shz_acdb_gateway + 12 is not mov x7, x28"
            }
            w.putInt(movOff, (0xaa0003e7L or (profile.graphRegister.toLong() shl 16)).toInt())
        }

        // Fill the payload's profile block.
        val profileSym = psym("shz_profile")
        require(profileSym >= segs[1].vaddr && profileSym + 44 <= segs[1].vaddr + segs[1].filesz) {
            "shz_profile is not initialized data"
        }
        val profileOff = offInt(segOffsets[1] + profileSym - segs[1].vaddr, "shz_profile offset")
        require(String(raw, profileOff, 8, Charsets.US_ASCII) == "SHZQLP1\u0000" && w.getInt(profileOff + 8) == 2) {
            "payload profile block magic/version"
        }
        w.putInt(profileOff + 12, u32Int(profileSym + delta, "profileRva"))
        w.putInt(profileOff + 16, u32Int(profile.spfFillReturnRva, "spfFillReturnRva"))
        w.putInt(profileOff + 20, u32Int(gotAlloc, "gotAlloc"))
        w.putInt(profileOff + 24, u32Int(gotFree, "gotFree"))
        w.putInt(profileOff + 28, u32Int(profile.encoderSg, "encoderSg"))
        w.putInt(profileOff + 32, u32Int(profile.graphPortOffset, "graphPortOffset"))
        w.putInt(profileOff + 36, if (profile.triggerOpen) 1 else 0)
        w.putInt(profileOff + 40, if (profile.notifyOpen) 1 else 0)

        validate(stock, raw, old, edits, stockPage)
        return Result(raw, Report(
            stockSha256 = stockSha,
            payloadSha256 = sha256(payload),
            patchedSha256 = sha256(raw),
            payloadDelta = delta,
            stateRva = psym("shz_state") + delta,
            profileRva = profileSym + delta,
            gotAllocRva = gotAlloc,
            gotFreeRva = gotFree,
            edits = edits,
        ))
    }

    private fun validate(stock: ByteArray, raw: ByteArray, old: Elf64, edits: List<Edit>, page: Long) {
        val allowed = HashSet<Int>()
        (0x20 until 0x30).forEach { allowed += it }
        (0x38 until 0x3a).forEach { allowed += it }
        (0x3c until 0x3e).forEach { allowed += it }
        edits.forEach { e -> (e.fileOffset until e.fileOffset + 4).forEach { allowed += it } }
        for (i in stock.indices) {
            require(stock[i] == raw[i] || i in allowed) { "unlisted change at file offset 0x${i.toString(16)}" }
        }
        val new = Elf64.validateLoads(raw, page)
        val oldDyn = old.section(".dynamic") ?: throw PatchException("stock has no .dynamic section")
        val newDyn = new.section(".dynamic") ?: throw PatchException("patched ELF has no .dynamic section")
        require(old.sectionData(oldDyn).contentEquals(new.sectionData(newDyn))) { "dynamic section changed" }
    }

    /** GOT address loaded by `adrp x16, page; ldr x17, [x16, #imm]` at [entry]. */
    private fun pltGot(elf: Elf64, entry: Long): Long {
        val adrp = elf.u32(elf.fileOffset(entry, 4))
        val ldr = elf.u32(elf.fileOffset(entry + 4, 4))
        require(adrp and 0x9f00001fL == 0x90000010L) { "PLT entry 0x${entry.toString(16)} has no adrp x16" }
        require(ldr and 0xffc003ffL == 0xf9400211L) { "PLT entry 0x${entry.toString(16)} has no ldr x17" }
        val imm = (((adrp shr 5) and 0x7ffffL) shl 2) or ((adrp shr 29) and 3L)
        val page = (entry and 0xfffL.inv()) + (signExtend(imm, 21) shl 12)
        return page + ((ldr shr 10) and 0xfffL) * 8
    }

    private fun blTarget(pc: Long, insn: Long): Long? =
        if (insn and 0xfc000000L == 0x94000000L) pc + signExtend(insn and 0x3ffffffL, 26) * 4 else null

    private fun branch(from: Long, to: Long): Long {
        val d = to - from
        require(d % 4 == 0L && d >= -(1L shl 27) && d < (1L shl 27)) { "branch out of range" }
        return 0x14000000L or ((d / 4) and 0x3ffffffL)
    }

    private fun signExtend(v: Long, bits: Int): Long = (v shl (64 - bits)) shr (64 - bits)
    private fun align(v: Long, a: Long): Long = (v + a - 1) / a * a
    private fun u32Int(v: Long, what: String): Int {
        require(v in 0L..0xffffffffL) { "$what out of 32-bit range: 0x${v.toString(16)}" }
        return v.toInt()
    }
    private fun offInt(v: Long, what: String): Int {
        require(v in 0L..Int.MAX_VALUE.toLong()) { "$what out of Int range: 0x${v.toString(16)}" }
        return v.toInt()
    }

    private fun putShdr(b: ByteBuffer, f: LongArray) {
        b.putInt(f[0].toInt()); b.putInt(f[1].toInt()); b.putLong(f[2]); b.putLong(f[3]); b.putLong(f[4])
        b.putLong(f[5]); b.putInt(f[6].toInt()); b.putInt(f[7].toInt()); b.putLong(f[8]); b.putLong(f[9])
    }

    private class Growable(initial: ByteArray) {
        private val out = ByteArrayOutputStream(initial.size * 2).apply { write(initial) }
        val size get() = out.size()
        fun padTo(n: Long) { while (out.size() < n) out.write(0) }
        fun append(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
