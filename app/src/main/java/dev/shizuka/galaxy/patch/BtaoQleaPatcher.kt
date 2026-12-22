// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Dynamically locates and patches the three QLEA V2 hook sites in any Qualcomm
 * AArch64 `/vendor/lib64/btaudio_offload_if.so` without hardcoded file offsets:
 *
 * 1. Two `AUDIO_FORMAT_LC3` (`0x2b000000`) format stores (`mov wD, #0x2b000000; str wD, [xRn]`)
 *    -> overridden to `CODEC_TYPE_APTX_AD_QLEA` (`0x30000000`) when `frame_duration == 15000 us`.
 * 2. One or more `audio_le_audio_config` fill blocks (`stur q?, [xBase, #0x59] ... b <return>`)
 *    -> populates `api_version=0x21`, `bit_depth=24`, `mode=1`, and 16-byte QLEA V2
 *       vendor_specific caps (`0f ff 0a 00 0b 11 00 02 28 01 ...`), then logs via
 *       `__android_log_print@plt`.
 *
 * Ganges (Z Fold8) has two LC3-config fill paths in `audio_get_codec_config`
 * that converge on one continuation; both are hooked at that common point.
 *
 * The AArch64 hook stub (248 bytes for one path, up to 512 bytes for multiple paths) is placed in the zero-filled page slack at the end
 * of the executable PT_LOAD segment (extending `p_filesz` and `p_memsz` within the
 * existing 16 KB page, requiring no new program header).
 */
object BtaoQleaPatcher {
    private const val MIN_PAGE = 0x1000L
    private const val MAX_PAGE = 0x4000L
    private const val STUB_BYTES = 256

    data class Sites(
        val fmtSites: List<Pair<Long, Int>>,   // (vaddr of `mov wD, #0x2b000000`, rd)
        val cfgBranchSite: Long,               // vaddr of `b <returnTarget>`
        val cfgReturnTarget: Long,             // original branch target
        val cfgBaseReg: Int,                   // register holding audio_le_audio_config* (e.g. x20)
        val frameDurSpOffset: Int,             // stack offset of frame_duration (e.g. 0x90 on S25, 0x80 on Fold8)
        val logPrintPlt: Long,                 // vaddr of __android_log_print@plt
        val rxPhdrIndex: Int,                  // PT_LOAD index of RX segment
        val caveVa: Long,                      // aligned VA inside RX page slack
        val caveFileOff: Int,                  // file offset of caveVa
        /** Original instruction at a shared continuation hook, replayed by the stub. */
        val cfgReplayWord: Long? = null,
        /** Space reserved for the hook stub inside the RX page slack. */
        val stubBytes: Int = STUB_BYTES,
    )

    fun analyze(stock: ByteArray): Sites {
        val elf = Elf64(stock)
        require(elf.machine == Elf64.EM_AARCH64 && elf.type == Elf64.ET_DYN) { "not an AArch64 shared object" }
        val logPlt = resolvePlt(elf, "__android_log_print")
            ?: throw PatchException("btaudio_offload_if.so does not import __android_log_print")
        val text = elf.section(".text") ?: throw PatchException("btaudio_offload_if.so has no .text")
        val textStart = text.addr
        val textEnd = text.addr + text.size

        // 1. Find `mov wD, #0x2b000000` immediately followed by `str wD, [xRn]`.
        val fmtSites = mutableListOf<Pair<Long, Int>>()
        var pc = textStart
        while (pc + 8 <= textEnd) {
            val i0 = u32At(elf, pc)
            if ((i0 and 0xffffffe0L) == 0x52a56000L) {
                val rd = (i0 and 0x1fL).toInt()
                val i1 = u32At(elf, pc + 4)
                // str w<rd>, [x<rn>, #0] => 0xb9000000 | (rn << 5) | rd
                if ((i1 and 0xfffffc1fL) == (0xb9000000L or rd.toLong())) {
                    fmtSites += pc to rd
                }
            }
            pc += 4
        }
        if (fmtSites.size != 2) {
            throw PatchException("expected 2 LC3 format sites in btaudio_offload_if.so, found ${fmtSites.size}")
        }

        // 2. Find `stur q?, [xBase, #0x59]` (one or more LC3 config fill blocks).
        val sturSites = mutableListOf<Pair<Long, Int>>()
        pc = textStart
        while (pc + 4 <= textEnd) {
            val insn = u32At(elf, pc)
            if ((insn and 0xfffffc00L) == 0x3c859000L) {
                val baseReg = ((insn shr 5) and 0x1fL).toInt()
                sturSites += pc to baseReg
            }
            pc += 4
        }
        if (sturSites.isEmpty()) {
            throw PatchException("expected at least 1 audio_le_audio_config block in btaudio_offload_if.so, found 0")
        }
        val bases = sturSites.map { it.second }.distinct()
        require(bases.size == 1 && bases.single() in 19..28) {
            "audio_le_audio_config base registers are not one callee-saved x19..x28"
        }
        val baseReg = bases.single()

        val blocks = sturSites.map { (sturPc, _) ->
            val branch = (1..24).firstNotNullOfOrNull { k ->
                val cur = sturPc + k * 4L
                if (cur + 4 > textEnd) null
                else bTarget(cur, u32At(elf, cur))?.let { cur to it }
            }
            val frameDur = findFrameDurationSpOffset(elf, sturPc, baseReg, textStart)
                ?: throw PatchException("could not determine frame_duration stack offset in btaudio_offload_if.so")
            Triple(sturPc, branch, frameDur)
        }
        val frameDurOff = blocks.map { it.third }.distinct().singleOrNull()
            ?: throw PatchException("audio_le_audio_config paths use different frame_duration stack offsets")

        // 3. Choose the config hook site. A single fill block hooks its terminating branch.
        //    Multiple fill paths (Ganges) must converge on one continuation; hook it once and replay
        //    the original instruction there.
        val branchSite: Long
        val returnTarget: Long
        val replayWord: Long?
        if (blocks.size == 1) {
            val bw = blocks.single().second
                ?: throw PatchException("could not find terminating branch after audio_le_audio_config fill")
            branchSite = bw.first
            returnTarget = bw.second
            replayWord = null
        } else {
            val branchBlocks = blocks.filter { it.second != null }
            val targets = branchBlocks.map { it.second!!.second }.distinct()
            if (targets.size != 1) {
                throw PatchException("multiple audio_le_audio_config blocks do not share one continuation")
            }
            val target = targets.single()
            if (blocks.any { it.first >= target } || target + 4 > textEnd) {
                throw PatchException("audio_le_audio_config continuation lies inside a fill block")
            }
            for ((sturPc, branch, _) in blocks) {
                if (branch == null) {
                    var pc2 = sturPc + 4
                    while (pc2 < target) {
                        if (isControlTransfer(u32At(elf, pc2))) {
                            throw PatchException("audio_le_audio_config path leaves before the shared continuation")
                        }
                        pc2 += 4
                    }
                }
            }
            val word = u32At(elf, target)
            if (!isSafeReplay(word)) {
                throw PatchException("audio_le_audio_config continuation is not a safe register move")
            }
            branchSite = target
            returnTarget = target + 4
            replayWord = word
        }
        // Each fill path must reach its hook point straight-line after the qword store.
        for ((sturPc, branch, _) in blocks) {
            val end = branch?.first ?: branchSite
            var pc2 = sturPc + 4
            while (pc2 < end) {
                if (isControlTransfer(u32At(elf, pc2))) {
                    throw PatchException("audio_le_audio_config path branches before its hook point")
                }
                pc2 += 4
            }
        }

        // 4. Find code cave in RX PT_LOAD page slack (64-byte aligned).
        val stubBytes = if (blocks.size == 1) STUB_BYTES else 512
        val rxIndex = elf.phdrs.indexOfFirst { it.type == Elf64.PT_LOAD && it.flags == 5 }
        if (rxIndex < 0) throw PatchException("btaudio_offload_if.so has no RX PT_LOAD segment")
        val rx = elf.phdrs[rxIndex]
        require(rx.filesz == rx.memsz && rx.offset >= 0 && rx.filesz >= 0 && rx.offset <= stock.size && rx.filesz <= stock.size - rx.offset) {
            "btaudio_offload_if.so RX segment has an unexpected layout"
        }
        val page = rx.align.takeIf { it in MIN_PAGE..MAX_PAGE && (it and (it - 1L)) == 0L } ?: MIN_PAGE
        val caveVa = (rx.vaddr + rx.filesz + 63L) and 63L.inv()
        val caveFileOff = (rx.offset + (caveVa - rx.vaddr)).toInt()
        val newSz = ((caveVa + stubBytes - rx.vaddr) + 0x7ffL) and 0x7ffL.inv()
        val pageEnd = ((rx.vaddr + rx.memsz + page - 1) / page) * page
        val nextOff = elf.phdrs.filter { it.type == Elf64.PT_LOAD && it.offset > rx.offset }.minOfOrNull { it.offset } ?: stock.size.toLong()
        val nextVa = elf.phdrs.filter { it.type == Elf64.PT_LOAD && it.vaddr > rx.vaddr }.minOfOrNull { it.vaddr } ?: Long.MAX_VALUE
        if (rx.vaddr + newSz > pageEnd || rx.vaddr + newSz > nextVa || rx.offset + newSz > nextOff || rx.offset + newSz > stock.size) {
            throw PatchException("RX page slack too small for QLEA hook stub")
        }
        val slackEnd = (rx.offset + newSz).toInt()
        for (off in caveFileOff until slackEnd) {
            if (stock[off] != 0.toByte()) {
                throw PatchException("RX code cave at 0x${caveVa.toString(16)} is not zero-filled")
            }
        }

        return Sites(fmtSites, branchSite, returnTarget, baseReg, frameDurOff, logPlt, rxIndex, caveVa, caveFileOff, replayWord, stubBytes)
    }

    fun patch(stock: ByteArray): ByteArray {
        val s = analyze(stock)
        val elf = Elf64(stock)
        val out = stock.copyOf()
        val w = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        // Extend RX PT_LOAD filesz/memsz to cover the cave (rounded up to 0x800 boundary within page).
        val rx = elf.phdrs[s.rxPhdrIndex]
        val newSz = ((s.caveVa + s.stubBytes - rx.vaddr) + 0x7ffL) and 0x7ffL.inv()
        val phOff = (elf.phoff + s.rxPhdrIndex * Elf64.PH_SIZE).toInt()
        w.putLong(phOff + 32, newSz)
        w.putLong(phOff + 40, newSz)

        // Emit hooks into the cave.
        var cur = s.caveVa
        fun emit(word: Long) {
            val off = (rx.offset + (cur - rx.vaddr)).toInt()
            w.putInt(off, word.toInt())
            cur += 4
        }

        // Scratch regs for format hooks (avoiding target rd and store base rn).
        fun emitFmtHook(site: Long, rd: Int): Long {
            val entry = cur
            val rn = ((u32At(elf, site + 4) shr 5) and 0x1fL).toInt()
            val scratch = listOf(9, 10, 11, 12, 13, 14, 15).filter { it != rd && it != rn }
            require(scratch.size >= 2) { "no free scratch registers for format hook at 0x${site.toString(16)}" }
            val tmp1 = scratch[0]
            val tmp2 = scratch[1]
            emit(ldrWSp(tmp1, s.frameDurSpOffset))     // ldr wT1, [sp, #frameDurSpOffset]
            emit(movzW(tmp2, 15000))                    // mov wT2, #15000
            emit(cmpW(tmp1, tmp2))                      // cmp wT1, wT2
            emit(movzWShift16(rd, 0x2b00))              // mov wRd, #0x2b000000
            emit(bCond(1, 8))                           // b.ne +8 (.Ldone)
            emit(movzWShift16(rd, 0x3000))              // mov wRd, #0x30000000
            emit(bInsn(cur, site + 4))                  // b site + 4
            return entry
        }

        val fmt0Entry = emitFmtHook(s.fmtSites[0].first, s.fmtSites[0].second)
        val fmt1Entry = emitFmtHook(s.fmtSites[1].first, s.fmtSites[1].second)

        // Config hook: check frame_duration == 15000, populate QLEA V2 24-bit fields + log.
        val cfgEntry = cur
        val b = s.cfgBaseReg
        val brDonePc = cur + 12
        emit(ldrWImm(8, b, 0x0c))                      // ldr w8, [xB, #0x0c]
        emit(movzW(9, 15000))                           // mov w9, #15000
        emit(cmpW(8, 9))                                // cmp w8, w9
        // Placeholder for b.ne .Ldone (patched once .Ldone VA is known)
        val bneOff = (rx.offset + (cur - rx.vaddr)).toInt()
        emit(0)
        emit(movzW(8, 0x21))                            // api_version = 0x21
        emit(strWImm(8, b, 0x00))
        emit(movzW(8, 24))                              // bit_depth = 24
        emit(strWImm(8, b, 0x10))
        emit(movzW(8, 1))                               // mode = 1
        emit(strWImm(8, b, 0x2c))
        val adrVsPc = cur
        val adrVsOff = (rx.offset + (cur - rx.vaddr)).toInt()
        emit(0)                                         // adr x9, .Lvs_v2
        emit(0x3dc00120L)                               // ldr q0, [x9]
        emit(0x3c819000L or (b.toLong() shl 5))         // stur q0, [xB, #0x19]
        emit(movzW(0, 4))                               // ANDROID_LOG_INFO
        val adrTagPc = cur
        val adrTagOff = (rx.offset + (cur - rx.vaddr)).toInt()
        emit(0)                                         // adr x1, .Ltag
        val adrFmtPc = cur
        val adrFmtOff = (rx.offset + (cur - rx.vaddr)).toInt()
        emit(0)                                         // adr x2, .Lfmt
        emit(ldrWImm(3, b, 0x04))                       // sampling_freq
        emit(ldrWImm(4, b, 0x08))                       // max_octets_per_frame
        emit(ldrWImm(5, b, 0x0c))                       // frame_duration
        emit(ldrWImm(6, b, 0x10))                       // bit_depth
        emit(blInsn(cur, s.logPrintPlt))                // bl __android_log_print@plt
        val donePc = cur
        s.cfgReplayWord?.let { emit(it) }               // replay the instruction replaced by the hook
        emit(bInsn(cur, s.cfgReturnTarget))             // b orig_return

        // Patch b.ne .Ldone
        w.putInt(bneOff, bCond(1, (donePc - brDonePc).toInt()).toInt())

        // Align to 16 bytes for .Lvs_v2
        while (cur % 16 != 0L) emit(0xd503201fL)        // nop
        val vsVa = cur
        val vsBytes = byteArrayOf(
            0x0f, 0xff.toByte(), 0x0a, 0x00, 0x0b, 0x11, 0x00, 0x02,
            0x28, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        val tagBytes = "QLEA_PROTO\u0000".toByteArray(Charsets.US_ASCII)
        val fmtBytes = "btaudio_offload_if: QLEA V2 active! fmt=0x30000000 sr=%u oct=%u fd=%u bits=%u\u0000".toByteArray(Charsets.US_ASCII)
        if (cur + vsBytes.size + tagBytes.size + fmtBytes.size > s.caveVa + s.stubBytes) {
            throw PatchException("QLEA btao stub overflow")
        }
        System.arraycopy(vsBytes, 0, out, (rx.offset + (vsVa - rx.vaddr)).toInt(), vsBytes.size)
        cur += vsBytes.size

        val tagVa = cur
        System.arraycopy(tagBytes, 0, out, (rx.offset + (tagVa - rx.vaddr)).toInt(), tagBytes.size)
        cur += tagBytes.size

        val fmtVa = cur
        System.arraycopy(fmtBytes, 0, out, (rx.offset + (fmtVa - rx.vaddr)).toInt(), fmtBytes.size)

        w.putInt(adrVsOff, adrInsn(9, adrVsPc, vsVa).toInt())
        w.putInt(adrTagOff, adrInsn(1, adrTagPc, tagVa).toInt())
        w.putInt(adrFmtOff, adrInsn(2, adrFmtPc, fmtVa).toInt())

        // Patch the 3 branch sites in .text.
        w.putInt(elf.fileOffset(s.fmtSites[0].first, 4), bInsn(s.fmtSites[0].first, fmt0Entry).toInt())
        w.putInt(elf.fileOffset(s.fmtSites[1].first, 4), bInsn(s.fmtSites[1].first, fmt1Entry).toInt())
        w.putInt(elf.fileOffset(s.cfgBranchSite, 4), bInsn(s.cfgBranchSite, cfgEntry).toInt())

        Elf64.validateLoads(out)
        return out
    }

    private fun findFrameDurationSpOffset(elf: Elf64, sturPc: Long, baseReg: Int, textStart: Long): Int? {
        val floor = maxOf(textStart, sturPc - 192)
        var pc = sturPc - 4
        while (pc >= floor) {
            val insn = u32At(elf, pc)
            var fdReg: Int? = null
            // stp wRt, wRt2, [xBase, #8] => stores wRt2 to [xBase, #12]
            if ((insn and 0xffff83e0L) == (0x29010000L or (baseReg.toLong() shl 5))) {
                fdReg = ((insn shr 10) and 0x1fL).toInt()
            }
            // str wRt, [xBase, #12] => 0xb9000c00 | (baseReg << 5) | rt
            if ((insn and 0xffffffe0L) == (0xb9000c00L or (baseReg.toLong() shl 5))) {
                fdReg = (insn and 0x1fL).toInt()
            }
            if (fdReg != null) {
                var back = pc - 4
                val stop = maxOf(floor, pc - 48)
                while (back >= stop) {
                    val bi = u32At(elf, back)
                    // ldr w<fdReg>, [sp, #imm] => 0xb94003e0 | fdReg (imm12 * 4)
                    if ((bi and 0xffc003ffL) == (0xb94003e0L or fdReg.toLong())) {
                        return (((bi shr 10) and 0xfffL) * 4L).toInt()
                    }
                    // ldp wA, wB, [sp, #imm] => 0x29400000; second register is at imm+4.
                    if ((bi and 0xbfc00000L) == 0x29400000L) {
                        val rn = ((bi shr 5) and 0x1fL).toInt()
                        val rt = (bi and 0x1fL).toInt()
                        val rt2 = ((bi shr 10) and 0x1fL).toInt()
                        if (rt == fdReg || rt2 == fdReg) {
                            if (rn != 31) return null
                            val imm = signExtend((bi shr 15) and 0x7fL, 7).toInt() * 4
                            if (imm < 0) return null
                            return imm + if (rt2 == fdReg) 4 else 0
                        }
                    }
                    // A load from any other base overwrites fdReg; do not reach past it.
                    if ((bi and 0xffc003ffL) == (0xb9400000L or fdReg.toLong())) return null
                    back -= 4
                }
            }
            pc -= 4
        }
        return null
    }

    private fun resolvePlt(elf: Elf64, symbol: String): Long? {
        val rela = elf.section(".rela.plt") ?: return null
        val plt = elf.section(".plt") ?: return null
        if (plt.size < 32 || rela.link !in elf.sections.indices) return null
        val relas = elf.relas(rela)
        if (relas.isEmpty()) return null
        val dynsym = elf.symbols(elf.sections[rela.link])
        // Support both 16-byte standard AArch64 PLT and 24-byte BTI/PAC PLT entries.
        val stride = ((plt.size - 32) / relas.size).takeIf { it == 16L || it == 24L } ?: 16L
        relas.forEachIndexed { i, r ->
            if (r.sym in dynsym.indices && dynsym[r.sym].name == symbol) {
                val entry = plt.addr + 32 + i * stride
                if (pltGot(elf, entry) == r.offset) return entry
            }
        }
        return null
    }

    /** GOT address loaded by `adrp x16, page; ldr x17, [x16, #imm]` (with optional leading `bti c`). */
    private fun pltGot(elf: Elf64, entry: Long): Long? {
        val w0 = u32At(elf, entry)
        val base = if (w0 == 0xd503245fL) entry + 4 else entry // skip optional `bti c`
        val adrp = u32At(elf, base)
        val ldr = u32At(elf, base + 4)
        if (adrp and 0x9f00001fL != 0x90000010L) return null
        if (ldr and 0xffc003ffL != 0xf9400211L) return null
        val imm = (((adrp shr 5) and 0x7ffffL) shl 2) or ((adrp shr 29) and 3L)
        val page = (base and 0xfffL.inv()) + (signExtend(imm, 21) shl 12)
        return page + ((ldr shr 10) and 0xfffL) * 8
    }

    private fun u32At(elf: Elf64, va: Long): Long = elf.u32(elf.fileOffset(va, 4))
    private fun bTarget(pc: Long, insn: Long): Long? =
        if ((insn and 0xfc000000L) == 0x14000000L) pc + signExtend(insn and 0x3ffffffL, 26) * 4 else null
    private fun isControlTransfer(insn: Long): Boolean =
        (insn and 0x7c000000L) == 0x14000000L ||        // b, bl
            (insn and 0xff000010L) == 0x54000000L ||    // b.cond
            (insn and 0x7e000000L) == 0x34000000L ||    // cbz, cbnz
            (insn and 0x7e000000L) == 0x36000000L ||    // tbz, tbnz
            (insn and 0xfe000000L) == 0xd6000000L       // br, blr, ret
    /** Only a register-to-register `mov xD, xM` is replayed after the hook. */
    private fun isSafeReplay(insn: Long): Boolean =
        (insn and 0xffe0ffe0L) == 0xaa0003e0L
    private fun signExtend(v: Long, bits: Int): Long = (v shl (64 - bits)) shr (64 - bits)

    private fun ldrWSp(rt: Int, off: Int): Long {
        require(off in 0..0x3ffc && off % 4 == 0) { "ldrWSp offset out of range: $off" }
        return 0xb94003e0L or (((off / 4).toLong() and 0xfffL) shl 10) or rt.toLong()
    }
    private fun ldrWImm(rt: Int, rn: Int, off: Int): Long {
        require(off in 0..0x3ffc && off % 4 == 0) { "ldrWImm offset out of range: $off" }
        return 0xb9400000L or (((off / 4).toLong() and 0xfffL) shl 10) or (rn.toLong() shl 5) or rt.toLong()
    }
    private fun strWImm(rt: Int, rn: Int, off: Int): Long {
        require(off in 0..0x3ffc && off % 4 == 0) { "strWImm offset out of range: $off" }
        return 0xb9000000L or (((off / 4).toLong() and 0xfffL) shl 10) or (rn.toLong() shl 5) or rt.toLong()
    }
    private fun movzW(rd: Int, imm16: Int): Long = 0x52800000L or ((imm16.toLong() and 0xffffL) shl 5) or rd.toLong()
    private fun movzWShift16(rd: Int, imm16: Int): Long = 0x52a00000L or ((imm16.toLong() and 0xffffL) shl 5) or rd.toLong()
    private fun cmpW(rn: Int, rm: Int): Long = 0x6b00001fL or (rm.toLong() shl 16) or (rn.toLong() shl 5)
    private fun bCond(cond: Int, byteOff: Int): Long {
        require(byteOff % 4 == 0 && byteOff >= -(1 shl 20) && byteOff < (1 shl 20)) { "bCond offset out of range: $byteOff" }
        return 0x54000000L or (((byteOff / 4).toLong() and 0x7ffffL) shl 5) or cond.toLong()
    }
    private fun bInsn(from: Long, to: Long): Long {
        val d = to - from
        require(d % 4 == 0L && d >= -(1L shl 27) && d < (1L shl 27)) { "branch out of range" }
        return 0x14000000L or ((d / 4) and 0x3ffffffL)
    }
    private fun blInsn(from: Long, to: Long): Long {
        val d = to - from
        require(d % 4 == 0L && d >= -(1L shl 27) && d < (1L shl 27)) { "bl out of range" }
        return 0x94000000L or ((d / 4) and 0x3ffffffL)
    }
    private fun adrInsn(rd: Int, pc: Long, target: Long): Long {
        val d = target - pc
        require(d >= -(1L shl 20) && d < (1L shl 20)) { "adr out of range" }
        val immlo = d and 3L
        val immhi = (d shr 2) and 0x7ffffL
        return 0x10000000L or (immlo shl 29) or (immhi shl 5) or rd.toLong()
    }
}
