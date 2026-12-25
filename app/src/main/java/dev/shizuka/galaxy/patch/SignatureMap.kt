// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayInputStream
import java.io.IOException
import org.tukaani.xz.XZInputStream

/**
 * Finds code from a profiled (template) build of a library in another build of it,
 * giving a template-to-build address map. Used by [QleaJniPatcher] and [AptxPort].
 *
 * A [Window] is a run of template instructions inside a named function, found by
 * symbol (`.dynsym` or the MiniDebugInfo `.gnu_debugdata` symtab; LTO's
 * `.llvm.<hash>` suffixes are dropped, and a name that two functions share is not
 * used). It must match exactly once inside the function, comparing every
 * instruction except PC-relative immediates and the page offsets that follow an
 * `adrp` ([A64.masksOf]). Each match maps every window instruction, every
 * PC-relative target in it (the page, for `adrp`) and every address an
 * `adrp` + `add`/`ldr #lo12` pair in it computes. A GOT slot is found by the
 * symbol of its dynamic relocation instead ([gotSlot]).
 *
 * Function-entry windows may carry an [EntryMode]. If a [Window] fails to match
 * in full inside its named function, [EntryMode.HOOK] verifies and maps only its
 * first [Window.hookPrefixWords] instructions plus the trampoline return address
 * (`templateVa + 4 * hookPrefixWords`), and [EntryMode.CALL] maps only the
 * function entry. [EntryMode.NONE] windows, ambiguous matches and the `.text`
 * fallback stay exact-match only.
 *
 * Register allocation, struct offsets and stack layout are compared, not adapted:
 * a build that differs there does not match, and the caller refuses to patch it.
 */
object SignatureMap {
    enum class EntryMode { NONE, CALL, HOOK }

    class Window(
        val name: String,
        val function: String,
        val templateVa: Long,
        hex: String,
        val entryMode: EntryMode = EntryMode.NONE,
        val hookPrefixWords: Int = 0,
    ) {
        init {
            require(hex.isNotEmpty() && hex.length % 8 == 0) { "$name: window hex length (${hex.length}) must be a positive multiple of 8" }
            require(entryMode != EntryMode.HOOK || hookPrefixWords in 1..(hex.length / 8)) {
                "$name: hookPrefixWords ($hookPrefixWords) must be in 1..${hex.length / 8} for a hook window"
            }
        }
        val words: LongArray = LongArray(hex.length / 8) {
            try {
                hex.substring(it * 8, it * 8 + 8).toLong(16)
            } catch (e: NumberFormatException) {
                throw PatchException("$name: invalid hex in window: ${e.message}")
            }
        }
        val masks: LongArray = A64.masksOf(words)
    }

    class Result(
        /** Template address -> this build's address. */
        val addresses: Map<Long, Long>,
        /** Template addresses of the instructions the windows compared (so their bytes are known to match). */
        val covered: Set<Long>,
    )

    private val LLVM_SUFFIX = Regex("""\.llvm\.\d+$""")
    private const val R_AARCH64_GLOB_DAT = 1025
    private const val R_AARCH64_JUMP_SLOT = 1026

    /**
     * Function symbols of [elf] by name: `.dynsym` plus the MiniDebugInfo symtab when present,
     * without `.llvm.<hash>` suffixes. Names that stand for two different functions are left out.
     */
    fun functionSymbols(elf: Elf64): Map<String, Elf64.Symbol> {
        val out = HashMap<String, Elf64.Symbol>()
        val ambiguous = HashSet<String>()
        fun add(list: List<Elf64.Symbol>) {
            for (s in list) {
                if (!s.isFunction || s.size <= 0 || s.value == 0L) continue
                val name = s.name.replace(LLVM_SUFFIX, "")
                val prev = out.putIfAbsent(name, s)
                if (prev != null && (prev.value != s.value || prev.size != s.size)) ambiguous += name
            }
        }
        elf.section(".dynsym")?.let { add(elf.symbols(it)) }
        elf.section(".gnu_debugdata")?.let { s ->
            val decompressed = try {
                XZInputStream(ByteArrayInputStream(elf.sectionData(s))).use { it.readBytes() }
            } catch (e: IOException) {
                throw PatchException("corrupt .gnu_debugdata XZ stream: ${e.message}")
            }
            val mini = Elf64(decompressed)
            mini.section(".symtab")?.let { add(mini.symbols(it)) }
        }
        return out - ambiguous
    }

    /** Matches every window in [elf]. Throws [PatchException] on any window that does not match exactly once. */
    fun match(elf: Elf64, windows: List<Window>, syms: Map<String, Elf64.Symbol> = functionSymbols(elf)): Result {
        val addresses = HashMap<Long, Long>()
        val covered = HashSet<Long>()
        fun map(template: Long, actual: Long, what: String) {
            val prev = addresses.putIfAbsent(template, actual)
            if (prev != null && prev != actual) {
                throw PatchException("$what: 0x${template.toString(16)} maps to both 0x${prev.toString(16)} and 0x${actual.toString(16)}")
            }
        }
        fun word(va: Long) = elf.u32(elf.fileOffset(va, 4))
        val textSec: Triple<Long, Long, Int>? by lazy {
            val (va, size) = elf.section(".text")?.takeIf { it.size > 0 }?.let { it.addr to it.size }
                ?: elf.phdrs.firstOrNull { it.type == Elf64.PT_LOAD && it.flags == 5 && it.filesz > 0 }
                    ?.let { it.vaddr to it.filesz }
                ?: return@lazy null
            val alignedVa = (va + 3L) and -4L
            val alignedSize = ((va + size - alignedVa) and -4L).coerceAtLeast(0L)
            if (alignedSize <= 0L) return@lazy null
            Triple(alignedVa, alignedVa + alignedSize, elf.fileOffset(alignedVa, alignedSize.toInt()))
        }
        fun isExecutableRange(va: Long, len: Long): Boolean {
            if (va and 3L != 0L || len <= 0L) return false
            return elf.phdrs.any { p ->
                if (p.type != Elf64.PT_LOAD || (p.flags and 1) == 0 || p.filesz <= 0L) return@any false
                if (va < p.vaddr || len > p.filesz || va - p.vaddr > p.filesz - len) return@any false
                val fileOff = p.offset + (va - p.vaddr)
                fileOff >= 0L && fileOff <= elf.raw.size.toLong() - len
            }
        }
        fun mapWords(w: Window, base: Long, count: Int) {
            for (i in 0 until count) {
                val tPc = w.templateVa + 4L * i
                val nPc = base + 4L * i
                map(tPc, nPc, w.name)
                covered += tPc
                val tw = w.words[i]
                val tTarget = A64.target(tw, tPc) ?: continue
                val nw = word(nPc)
                val nTarget = A64.target(nw, nPc)!!
                map(tTarget, nTarget, w.name)
                if (!A64.isAdrp(tw)) continue
                // The address the adrp's page offset completes (same instruction, by the masks, in both builds).
                for (j in i + 1 until minOf(i + 6, count)) {
                    val lo = A64.lo12(w.words[j]) ?: continue
                    if (((w.words[j] shr 5) and 0x1f) != (tw and 0x1f)) continue
                    map(tTarget + lo, nTarget + A64.lo12(word(base + 4L * j))!!, w.name)
                    break
                }
            }
        }
        for (w in windows) {
            val f = syms[w.function]
            if (f == null) {
                val (startVa, endVa, startOff) = textSec
                    ?: throw PatchException("${w.name}: function not found (${w.function.take(60)}…)")
                val hits = mutableListOf<Long>()
                val w0 = w.words[0] and w.masks[0]
                val m0 = w.masks[0]
                val limit = (endVa - startVa - 4L * w.words.size).toInt()
                var rel = 0
                while (rel <= limit) {
                    if ((elf.u32(startOff + rel) and m0) == w0) {
                        var ok = true
                        for (i in 1 until w.words.size) {
                            if ((elf.u32(startOff + rel + 4 * i) and w.masks[i]) != (w.words[i] and w.masks[i])) {
                                ok = false
                                break
                            }
                        }
                        if (ok) {
                            hits += startVa + rel
                            if (hits.size > 1) break
                        }
                    }
                    rel += 4
                }
                if (hits.size != 1) throw PatchException("${w.name}: ${hits.size} matches in .text fallback (${w.function.take(60)}…), expected 1")
                mapWords(w, hits.single(), w.words.size)
                continue
            }
            val noMatch = "${w.name}: 0 matches in ${w.function.take(60)}…, expected 1"
            if (w.entryMode != EntryMode.NONE) {
                val fullLen = 4L * w.words.size
                if (f.size >= fullLen && isExecutableRange(f.value, fullLen) &&
                    w.words.indices.all { i -> (word(f.value + 4L * i) and w.masks[i]) == (w.words[i] and w.masks[i]) }
                ) {
                    mapWords(w, f.value, w.words.size)
                    continue
                }
                when (w.entryMode) {
                    EntryMode.HOOK -> {
                        val needed = 4L * (w.hookPrefixWords + 1)
                        if (f.size < needed || !isExecutableRange(f.value, needed)) throw PatchException(noMatch)
                        val prefixMatches = (0 until w.hookPrefixWords).all { i ->
                            (word(f.value + 4L * i) and w.masks[i]) == (w.words[i] and w.masks[i])
                        }
                        if (!prefixMatches) throw PatchException(noMatch)
                        mapWords(w, f.value, w.hookPrefixWords)
                        // The trampoline jumps back here; the instruction at this address is not verified.
                        map(w.templateVa + 4L * w.hookPrefixWords, f.value + 4L * w.hookPrefixWords, w.name)
                    }
                    EntryMode.CALL -> {
                        if (f.size < 4L || !isExecutableRange(f.value, 4L)) throw PatchException(noMatch)
                        map(w.templateVa, f.value, w.name)
                    }
                    EntryMode.NONE -> error("unreachable")
                }
                continue
            }
            val hits = mutableListOf<Long>()
            var pc = f.value
            while (pc + 4L * w.words.size <= f.value + f.size) {
                if (w.words.indices.all { i -> (word(pc + 4L * i) and w.masks[i]) == (w.words[i] and w.masks[i]) }) hits += pc
                pc += 4
            }
            if (hits.size != 1) throw PatchException("${w.name}: ${hits.size} matches in ${w.function.take(60)}…, expected 1")
            mapWords(w, hits.single(), w.words.size)
        }
        return Result(addresses, covered)
    }

    /** The GOT slot [symbol]'s GLOB_DAT or JUMP_SLOT relocation fills. */
    fun gotSlot(elf: Elf64, symbol: String): Long {
        val dynsym = elf.section(".dynsym") ?: throw PatchException("no .dynsym")
        val names = elf.symbols(dynsym).map { it.name }
        val hits = elf.sections.filter { it.type == Elf64.SHT_RELA && it.link == elf.sections.indexOf(dynsym) }
            .flatMap { elf.relas(it) }
            .filter { (it.type == R_AARCH64_GLOB_DAT || it.type == R_AARCH64_JUMP_SLOT) && names.getOrNull(it.sym) == symbol }
            .map { it.offset }.distinct()
        if (hits.size != 1) throw PatchException("GOT slot of $symbol: ${hits.size} found, expected 1")
        return hits.single()
    }
}

/** AArch64 PC-relative instructions. */
object A64 {
    fun isAdrp(w: Long) = w and 0x9f000000L == 0x90000000L

    /** Mask keeping everything but the PC-relative immediate, or null if [w] is not PC-relative. */
    fun pcRelMask(w: Long): Long? = when {
        w and 0x7c000000L == 0x14000000L -> 0xfc000000L // b, bl
        w and 0xff000010L == 0x54000000L -> 0xff00001fL // b.cond
        w and 0x7e000000L == 0x34000000L -> 0xff00001fL // cbz, cbnz
        w and 0x7e000000L == 0x36000000L -> 0xfff8001fL // tbz, tbnz
        w and 0x1f000000L == 0x10000000L -> 0x9f00001fL // adr, adrp
        w and 0x3b000000L == 0x18000000L -> 0xff00001fL // ldr (literal)
        else -> null
    }

    /** The byte offset of `add x, x, #lo12` or `ldr w/x, [x, #lo12]` (the forms [masksOf] frees), else null. */
    fun lo12(w: Long): Long? = when {
        w and 0xffc00000L == 0x91000000L -> (w shr 10) and 0xfffL
        w and 0xbfc00000L == 0xb9400000L -> ((w shr 10) and 0xfffL) shl (w shr 30).toInt()
        else -> null
    }

    /** Comparison masks: PC-relative immediates and the page offsets (add/ldr #lo12) that use an earlier adrp register are free. */
    fun masksOf(words: LongArray): LongArray {
        val adrpRegs = HashSet<Int>()
        return LongArray(words.size) { i ->
            val w = words[i]
            val rd = (w and 0x1f).toInt()
            pcRelMask(w)?.also {
                when {
                    isAdrp(w) -> adrpRegs += rd
                    w and 0x9f000000L == 0x10000000L || (w and 0x3b000000L == 0x18000000L && (w and 0x04000000L) == 0L) ->
                        adrpRegs.remove(rd)
                }
            } ?: run {
                val rn = ((w shr 5) and 0x1f).toInt()
                val mask = if (rn in adrpRegs && lo12(w) != null) 0xffc003ffL else 0xffffffffL
                if (writesGpRd(w)) {
                    adrpRegs.remove(rd)
                    if ((w and 0x3a400000L) == 0x28400000L) adrpRegs.remove(((w shr 10) and 0x1f).toInt())
                }
                mask
            }
        }
    }

    private fun writesGpRd(w: Long): Boolean {
        val op0 = ((w shr 25) and 0xfL).toInt()
        return when {
            (op0 and 0xe) == 0x8 -> true // Data Processing - Immediate
            (op0 and 0x7) == 0x5 -> true // Data Processing - Register
            (op0 and 0x5) == 0x4 && (w and 0x04000000L) == 0L && (w and 0x00400000L) != 0L -> true // GP Loads
            (w and 0xfff00000L) == 0xd5300000L -> true // MRS
            else -> false
        }
    }

    /** Where a PC-relative instruction at [pc] points (the page for adrp), or null. */
    fun target(w: Long, pc: Long): Long? = when {
        w and 0x7c000000L == 0x14000000L -> pc + sx(w and 0x3ffffffL, 26) * 4
        w and 0xff000010L == 0x54000000L || w and 0x7e000000L == 0x34000000L || w and 0x3b000000L == 0x18000000L ->
            pc + sx((w shr 5) and 0x7ffffL, 19) * 4
        w and 0x7e000000L == 0x36000000L -> pc + sx((w shr 5) and 0x3fffL, 14) * 4
        w and 0x1f000000L == 0x10000000L -> {
            val imm = sx((((w shr 5) and 0x7ffffL) shl 2) or ((w shr 29) and 3L), 21)
            if (isAdrp(w)) (pc and 0xfffL.inv()) + (imm shl 12) else pc + imm
        }
        else -> null
    }

    /** [w] re-encoded at [pc] to point to [to]. */
    fun encode(w: Long, pc: Long, to: Long): Long {
        fun fit(v: Long, bits: Int, what: String): Long {
            if (v < -(1L shl (bits - 1)) || v >= (1L shl (bits - 1))) throw PatchException("$what out of range at 0x${pc.toString(16)}")
            return v and ((1L shl bits) - 1)
        }
        val m = pcRelMask(w) ?: throw PatchException("not PC-relative: 0x${w.toString(16)}")
        val keep = w and m
        return when {
            w and 0x7c000000L == 0x14000000L -> keep or fit(word(to - pc), 26, "branch")
            w and 0x7e000000L == 0x36000000L -> keep or (fit(word(to - pc), 14, "tbz") shl 5)
            w and 0x1f000000L == 0x10000000L -> {
                val d = if (isAdrp(w)) {
                    if (to and 0xfffL != 0L) throw PatchException("adrp to unaligned page at 0x${pc.toString(16)}")
                    (to - (pc and 0xfffL.inv())) shr 12
                } else to - pc
                val v = fit(d, 21, "adr")
                keep or ((v and 3L) shl 29) or ((v shr 2) shl 5)
            }
            else -> keep or (fit(word(to - pc), 19, "branch") shl 5)
        }
    }

    private fun word(d: Long): Long {
        if (d % 4 != 0L) throw PatchException("unaligned branch")
        return d / 4
    }

    private fun sx(v: Long, bits: Int): Long = (v shl (64 - bits)) shr (64 - bits)
}
