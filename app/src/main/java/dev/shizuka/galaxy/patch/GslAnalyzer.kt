// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

/**
 * Dynamically locates the quality-lock hook parameters inside any Qualcomm
 * AArch64 `libar-gsl.so` (Snapdragon 8 Gen 2 / 8 Gen 3 / 8 Elite, across
 * Samsung models and OTA updates) without hardcoded build offsets or SHA-256s:
 *
 * 1. Resolves `acdb_ioctl@plt` and `gsl_send_spf_cmd_wait_for_basic_rsp@plt`
 *    via `.rela.plt` / `.plt`.
 * 2. Finds the `ACDB_CMD_GET_SUBGRAPH_DATA` (`0xacdb0002`, req=24, rsp=28)
 *    call inside `gsl_graph_open_sgids_and_connections` that fills the SPF
 *    open blob (identified by its error-path log strings and proximity to
 *    `gsl_send_spf_cmd_wait_for_basic_rsp`).
 * 3. Extracts the callee-saved register holding `struct gsl_graph *` (`x19..x28`)
 *    from the function prologue (`mov xR, x0`) / basic_rsp argument (`add x1, xR, #imm`).
 * 4. Extracts `graph->src_port` offset from the `APM_CMD_GRAPH_OPEN` (`0x01001000`)
 *    packet allocation setup (`ldr w1, [xR, #off]`).
 */
object GslAnalyzer {
    const val DEFAULT_ENCODER_SG = 0xb00000abL
    private const val ACDB_CMD_GET_SUBGRAPH_DATA = 0xacdb0002L
    private const val APM_CMD_GRAPH_OPEN = 0x01001000L
    private const val PACIASP = 0xd503233fL

    fun analyze(
        stock: ByteArray,
        encoderSg: Long = DEFAULT_ENCODER_SG,
        triggerOpen: Boolean = false,
        notifyOpen: Boolean = false,
    ): GslProfile {
        val elf = Elf64(stock)
        require(elf.machine == Elf64.EM_AARCH64 && elf.type == Elf64.ET_DYN) { "not an AArch64 shared object" }
        val rela = elf.section(".rela.plt") ?: throw PatchException("libar-gsl.so has no .rela.plt")
        val plt = elf.section(".plt") ?: throw PatchException("libar-gsl.so has no .plt")
        val relas = elf.relas(rela)
        if (relas.isEmpty()) throw PatchException("libar-gsl.so .rela.plt is empty")
        require(plt.size >= 32) { "libar-gsl.so .plt is too small" }
        require(rela.link in elf.sections.indices) { "libar-gsl.so .rela.plt has invalid symbol table link" }
        val stride = ((plt.size - 32) / relas.size).takeIf { it == 16L || it == 24L } ?: 24L
        val dynsym = elf.symbols(elf.sections[rela.link])
        val pltByName = mutableMapOf<String, Long>()
        relas.forEachIndexed { i, r ->
            require(r.sym in dynsym.indices) { "libar-gsl.so .rela.plt[$i] has out-of-bounds symbol index ${r.sym}" }
            val name = dynsym[r.sym].name
            if (name in GslPatcher.HOOKS || name == "__gpr_cmd_alloc_ext" || name == "__gpr_cmd_free") {
                val entry = plt.addr + 32 + i * stride
                require(pltGot(elf, entry) == r.offset) { "PLT entry for $name does not load its GOT slot" }
                pltByName[name] = entry
            }
        }
        val acdbPlt = pltByName["acdb_ioctl"] ?: throw PatchException("libar-gsl.so does not import acdb_ioctl")
        val basicPlt = pltByName["gsl_send_spf_cmd_wait_for_basic_rsp"]
            ?: throw PatchException("libar-gsl.so does not import gsl_send_spf_cmd_wait_for_basic_rsp")
        val missing = GslPatcher.HOOKS.keys.filter { it !in pltByName }
        if (missing.isNotEmpty()) throw PatchException("libar-gsl.so missing PLT imports: $missing")

        val text = elf.section(".text") ?: throw PatchException("libar-gsl.so has no .text")
        val textStart = text.addr
        val textEnd = text.addr + text.size

        // Find all `bl acdb_ioctl@plt` passing ACDB_CMD_GET_SUBGRAPH_DATA (0xacdb0002, w2=24, w4=28)
        // inside `gsl_graph_open_sgids_and_connections`.
        val candidates = mutableListOf<Long>()
        var pc = textStart
        while (pc + 4 <= textEnd) {
            val insn = u32At(elf, pc)
            if (blTarget(pc, insn) == acdbPlt && isGetSubgraphDataCall(elf, pc, textStart)) {
                val strings = adrpAddStrings(elf, stock, pc, minOf(textEnd, pc + 0xb0))
                val inOpenFn = strings.any { it.contains("gsl_graph_open_sgids_and_connections") }
                val isGetDataFail = strings.any { it.contains("get subgraph data failed") }
                if (inOpenFn && isGetDataFail) candidates += pc
            }
            pc += 4
        }
        if (candidates.isEmpty()) {
            throw PatchException("could not locate ACDB_CMD_GET_SUBGRAPH_DATA in gsl_graph_open_sgids_and_connections")
        }

        // The SPF-fill call is the one followed by "spf blob size for open is zero" or the
        // last candidate before `bl gsl_send_spf_cmd_wait_for_basic_rsp@plt`.
        val callSite = candidates.firstOrNull { site ->
            adrpAddStrings(elf, stock, site, minOf(textEnd, site + 0xb0)).any { it.contains("spf blob size for open is zero") }
        } ?: candidates.last()

        val funcStart = findFunctionStart(elf, callSite, textStart)
        val funcEnd = findFunctionEnd(elf, callSite, textEnd)

        val graphReg = findGraphRegister(elf, funcStart, callSite, funcEnd, basicPlt)
            ?: throw PatchException("could not determine gsl_graph register in gsl_graph_open_sgids_and_connections")
        val portOffset = findGraphPortOffset(elf, funcStart, callSite, funcEnd, graphReg)
            ?: throw PatchException("could not determine gsl_graph src_port offset")

        return GslProfile(
            stockSha256 = GslPatcher.sha256(stock),
            spfFillReturnRva = callSite + 4,
            encoderSg = encoderSg,
            graphPortOffset = portOffset,
            graphRegister = graphReg,
            triggerOpen = triggerOpen,
            notifyOpen = notifyOpen,
        )
    }

    private fun isGetSubgraphDataCall(elf: Elf64, pc: Long, textStart: Long): Boolean {
        var w0Lo: Long? = null
        var w0Hi: Long? = null
        var w2: Long? = null
        var w4: Long? = null
        var cur = pc - 4
        val floor = maxOf(textStart, pc - 128)
        while (cur >= floor) {
            val insn = u32At(elf, cur)
            // Stop at an earlier call so we don't bleed across calls.
            if (insn and 0xfc000000L == 0x94000000L) break
            val rd = (insn and 0x1fL).toInt()
            if (insn and 0xff800000L == 0x52800000L) { // movz wD, #imm16, lsl #shift
                val imm = (insn shr 5) and 0xffffL
                val shift = ((insn shr 21) and 3L).toInt() * 16
                if (shift == 0) {
                    if (rd == 0 && w0Lo == null) w0Lo = imm
                    if (rd == 2 && w2 == null) w2 = imm
                    if (rd == 4 && w4 == null) w4 = imm
                }
            } else if (insn and 0xff800000L == 0x72800000L) { // movk wD, #imm16, lsl #shift
                val imm = (insn shr 5) and 0xffffL
                val shift = ((insn shr 21) and 3L).toInt() * 16
                if (rd == 0 && shift == 16 && w0Hi == null) w0Hi = imm
            }
            cur -= 4
        }
        val cmd = if (w0Lo != null && w0Hi != null) (w0Hi shl 16) or w0Lo else return false
        return cmd == ACDB_CMD_GET_SUBGRAPH_DATA && w2 == 24L && w4 == 28L
    }

    private fun findFunctionStart(elf: Elf64, callSite: Long, textStart: Long): Long {
        val floor = maxOf(textStart, callSite - 0x2000)
        var cur = callSite - 4
        while (cur >= floor) {
            if (u32At(elf, cur) == PACIASP) return cur
            cur -= 4
        }
        // Fallback for non-PAC builds: `sub sp, sp, #imm` followed shortly by `stp x29, x30`.
        cur = callSite - 4
        while (cur >= floor) {
            val insn = u32At(elf, cur)
            if (insn and 0xffc003ffL == 0xd10003ffL) {
                for (k in 1..6) {
                    val next = cur + k * 4L
                    if (next < callSite && (u32At(elf, next) and 0xffc07fffL) == 0xa9007bfdL) return cur
                }
            }
            cur -= 4
        }
        return floor
    }

    private fun findFunctionEnd(elf: Elf64, callSite: Long, textEnd: Long): Long {
        val ceil = minOf(textEnd, callSite + 0x1000)
        var cur = callSite + 4
        while (cur + 4 <= ceil) {
            if (u32At(elf, cur) == PACIASP) return cur
            cur += 4
        }
        return ceil
    }

    private fun findGraphRegister(elf: Elf64, funcStart: Long, callSite: Long, funcEnd: Long, basicPlt: Long): Int? {
        // 1. Check `add x1, xR, #imm` right before `bl gsl_send_spf_cmd_wait_for_basic_rsp@plt`.
        var fromBasic: Int? = null
        var pc = callSite + 4
        while (pc + 4 <= funcEnd) {
            if (blTarget(pc, u32At(elf, pc)) == basicPlt) {
                var back = pc - 4
                val stop = maxOf(callSite, pc - 32)
                while (back >= stop) {
                    val insn = u32At(elf, back)
                    // add x1, xRn, #imm12
                    if (insn and 0xffc0001fL == 0x91000001L) {
                        val rn = ((insn shr 5) and 0x1fL).toInt()
                        if (rn in 19..28) {
                            fromBasic = rn
                            break
                        }
                    }
                    back -= 4
                }
                if (fromBasic != null) break
            }
            pc += 4
        }
        // 2. Check prologue `mov xR, x0` (`orr xR, xzr, x0` == 0xaa0003e0 | R).
        var fromPrologue: Int? = null
        val proEnd = minOf(callSite, funcStart + 0x80)
        pc = funcStart
        while (pc + 4 <= proEnd) {
            val insn = u32At(elf, pc)
            if (insn and 0xffffffe0L == 0xaa0003e0L) {
                val rd = (insn and 0x1fL).toInt()
                if (rd in 19..28) {
                    fromPrologue = rd
                    break
                }
            }
            pc += 4
        }
        if (fromPrologue != null && fromBasic != null && fromPrologue != fromBasic) {
            throw PatchException("conflicting gsl_graph registers: prologue=x$fromPrologue, basic_rsp=x$fromBasic")
        }
        return fromPrologue ?: fromBasic
    }

    private fun findGraphPortOffset(elf: Elf64, funcStart: Long, callSite: Long, funcEnd: Long, graphReg: Int): Long? {
        // Primary: `ldr w1, [x<graphReg>, #imm]` next to `APM_CMD_GRAPH_OPEN` (0x01001000).
        var pc = funcStart
        while (pc + 4 <= callSite) {
            val insn = u32At(elf, pc)
            if (insn == 0x72a02000L) { // movk w0, #0x100, lsl #16
                var hasLo = false
                var hasW2 = false
                var hasW3 = false
                var portOff: Long? = null
                val lo = maxOf(funcStart, pc - 48)
                val hi = minOf(callSite, pc + 32)
                var cur = lo
                while (cur + 4 <= hi) {
                    val bi = u32At(elf, cur)
                    if (bi == 0x52820000L) hasLo = true // mov w0, #0x1000
                    if (bi == 0x52800022L) hasW2 = true // mov w2, #1
                    if (bi == 0x52800203L) hasW3 = true // mov w3, #0x10
                    // ldr w1, [x<graphReg>, #imm]
                    if ((bi and 0xffc003ffL) == (0xb9400001L or (graphReg.toLong() shl 5))) {
                        portOff = ((bi shr 10) and 0xfffL) * 4L
                    }
                    cur += 4
                }
                if (hasLo && hasW2 && hasW3 && portOff != null && portOff > 0) {
                    return portOff
                }
            }
            pc += 4
        }
        // Fallback: `ldr w?, [x<graphReg>, #imm]` between callSite and funcEnd (debug dump uses src_port).
        pc = callSite + 4
        while (pc + 4 <= funcEnd) {
            val insn = u32At(elf, pc)
            if ((insn and 0xffc003e0L) == (0xb9400000L or (graphReg.toLong() shl 5))) {
                val off = ((insn shr 10) and 0xfffL) * 4L
                if (off in 0x40..0x200) return off
            }
            pc += 4
        }
        return null
    }

    private fun adrpAddStrings(elf: Elf64, raw: ByteArray, start: Long, stop: Long): List<String> {
        val pages = HashMap<Int, Long>()
        val out = mutableListOf<String>()
        var pc = start
        while (pc + 4 <= stop) {
            val insn = u32At(elf, pc)
            val rd = (insn and 0x1fL).toInt()
            if (insn and 0x9f000000L == 0x90000000L) { // adrp
                val imm = (((insn shr 5) and 0x7ffffL) shl 2) or ((insn shr 29) and 3L)
                pages[rd] = (pc and 0xfffL.inv()) + (signExtend(imm, 21) shl 12)
            } else if (insn and 0xffc00000L == 0x91000000L) { // add imm
                val rn = ((insn shr 5) and 0x1fL).toInt()
                val imm12 = (insn shr 10) and 0xfffL
                val page = pages[rn]
                if (page != null) {
                    val va = page + imm12
                    readCString(elf, raw, va)?.let { out += it }
                }
            }
            pc += 4
        }
        return out
    }

    private fun readCString(elf: Elf64, raw: ByteArray, va: Long): String? {
        val off = runCatching { elf.fileOffset(va, 1) }.getOrNull() ?: return null
        var end = off
        val limit = minOf(raw.size, off + 200)
        while (end < limit && raw[end] != 0.toByte()) {
            val b = raw[end].toInt() and 0xff
            if (b < 0x20 || b >= 0x7f) return null
            end++
        }
        if (end == off || end >= limit) return null
        return String(raw, off, end - off, Charsets.US_ASCII)
    }

    /** GOT address loaded by `adrp x16, page; ldr x17, [x16, #imm]` (with optional leading `bti c`). */
    private fun pltGot(elf: Elf64, entry: Long): Long? {
        val w0 = u32At(elf, entry)
        val base = if (w0 == 0xd503245fL) entry + 4 else entry
        val adrp = u32At(elf, base)
        val ldr = u32At(elf, base + 4)
        if (adrp and 0x9f00001fL != 0x90000010L) return null
        if (ldr and 0xffc003ffL != 0xf9400211L) return null
        val imm = (((adrp shr 5) and 0x7ffffL) shl 2) or ((adrp shr 29) and 3L)
        val page = (base and 0xfffL.inv()) + (signExtend(imm, 21) shl 12)
        return page + ((ldr shr 10) and 0xfffL) * 8
    }

    private fun u32At(elf: Elf64, va: Long): Long = elf.u32(elf.fileOffset(va, 4))

    private fun blTarget(pc: Long, insn: Long): Long? =
        if (insn and 0xfc000000L == 0x94000000L) pc + signExtend(insn and 0x3ffffffL, 26) * 4 else null

    private fun signExtend(v: Long, bits: Int): Long = (v shl (64 - bits)) shr (64 - bits)
}
