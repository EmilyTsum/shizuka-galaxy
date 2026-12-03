// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.tukaani.xz.XZInputStream

/**
 * Ports the QLEA V2 hooks in `libbluetooth_jni.so` from the profiled build (the
 * template: SM-S931Z DZIF, `native/qlea/samsung-dzif/btjni_hook.S`) to another
 * build of the same Bluetooth stack, such as another Snapdragon Galaxy model or an
 * OTA, without its offsets.
 *
 * Each hook site, resume point and stock branch target the stub uses lies in one of
 * [WINDOWS]: a run of template instructions inside a named function. The function
 * is found by symbol (`.dynsym` or the MiniDebugInfo `.gnu_debugdata` symtab), and
 * the window must match exactly once inside it, comparing every instruction except
 * PC-relative immediates and the page offsets that follow an `adrp`. Matching every
 * window gives the template-to-build address map; the template stub (the 800-byte
 * cave edit in `qlea.json`) and the site branches are then re-encoded through it.
 *
 * Register allocation, struct offsets and stack layout are compared, not adapted:
 * a build that differs there fails to match and the feature stays unsupported.
 */
object QleaJniPatcher {
    class Window(val name: String, val function: String, val templateVa: Long, hex: String) {
        val words: LongArray = LongArray(hex.length / 8) { hex.substring(it * 8, it * 8 + 8).toLong(16) }
        val masks: LongArray = masksOf(words)
    }

    /** Generated from the DZIF stock build; each matches exactly once in its function there. */
    val WINDOWS = listOf(
        Window("core", "_ZNK9bluetooth8le_audio5types13LeAudioLtvMap20GetAsCoreCodecConfigEv", 0x565468L, "d503233ff800865ed10303ffa9067bfda9076ffc"),
        Window("interval", "_ZNK9bluetooth8le_audio5types18CodecConfigSetting17GetDataIntervalUsEv", 0x565cacL, "d503233ff800865ed10243ffa9067bfdf9003bf5"),
        Window("bps", "_ZNK9bluetooth8le_audio5types18CodecConfigSetting16GetBitsPerSampleEv", 0x565e24L, "d503233ff800865ed10203ffa9067bfdf9003bf3"),
        Window("pac", "_ZN9bluetooth8le_audio5utils28GetConfigurationSupportedPacERKNSt3__16vectorINS2_5tupleIJNS0_5types8hdl_pairENS3_INS5_13acs_ac_recordENS2_9allocatorIS7_EEEEEEENS8_ISB_EEEERKNS5_18CodecConfigSettingE", 0x56e8fcL, "f81b03b79423c009394002887100191f54001181f9400f28b50001a8"),
        Window("pac_accept", "_ZN9bluetooth8le_audio5utils28GetConfigurationSupportedPacERKNSt3__16vectorINS2_5tupleIJNS0_5types8hdl_pairENS3_INS5_13acs_ac_recordENS2_9allocatorIS7_EEEEEEENS8_ISB_EEEERKNS5_18CodecConfigSettingE", 0x56eef4L, "9423be8caa1f03f9f9400be8f9401508f85f03a9eb09011f54000181"),
        Window("offload", "_ZN9bluetooth8le_audio12CodecManager5StartERKNSt3__16vectorINS0_23btle_audio_codec_configENS2_9allocatorIS4_EEEE", 0x52d61cL, "a9405a9714000002910b82f7eb1602ff54ffff00394123887100191f54ffff61394122e87100191f54ffff0191014380"),
        Window("offload_match", "_ZN9bluetooth8le_audio12CodecManager5StartERKNSt3__16vectorINS0_23btle_audio_codec_configENS2_9allocatorIS4_EEEE", 0x52d6e8L, "54fff9e10a09032835fff9a8f9403be891000508f9003be8"),
        Window("fd_fwd", "_GLOBAL__sub_I_le_audio_types.cc", 0x56d1a8L, "528005009423d4f5d2800028a9007c1ff2c4e208f9000815f801c008f90002c0f9400288f9400108b4000088f9000288f94002c114000002aa0003e1f940068097fa9248f9400a8891000508f9000a88f00049a1d503201f10df44e0f9474821"),
        Window("fd_rev", "_GLOBAL__sub_I_le_audio_types.cc", 0x56d2acL, "528005009423d4b4d284e208a9007c1ff2c00028f9000813f801c008f90002a0f9400288f9400108b4000088f9000288f94002a114000002aa0003e1f940068097fa9207f9400a8891000508f9000a88f00049a1d503201f10fc94a0f9475021"),
        Window("enable_sz", "_ZN9bluetooth8le_audio13client_parser4ascs19PrepareAseCtpEnableERKNSt3__16vectorINS2_10ctp_enableENS3_9allocatorIS5_EEEERNS4_IhNS6_IhEEEE", 0x527040L, "110009597108073f54000642a940a90bcb0b014af104015f540007e2910081080b0a0339eb09011f54fffee1"),
        Window("enable_md", "_ZN9bluetooth8le_audio13client_parser4ascs19PrepareAseCtpEnableERKNSt3__16vectorINS2_10ctp_enableENS3_9allocatorIS5_EEEERNS4_IhNS6_IhEEEE", 0x527290L, "394002a839000308b94012a8b9400aa94b0901083900070891000b18a940a2a0cb000101"),
        Window("enable_app", "_ZN9bluetooth8le_audio13client_parser4ascs19PrepareAseCtpEnableERKNSt3__16vectorINS2_10ctp_enableENS3_9allocatorIS5_EEEERNS4_IhNS6_IhEEEE", 0x5272c0L, "38286b0991000508a940a6a0cb000121eb21411f54ffff438b080318910023e8941fc27e"),
        Window("inject", "_ZN12_GLOBAL__N_128LeAudioGroupStateMachineImpl26ProcessHciNotifOnCigCreateEPN9bluetooth8le_audio18LeAudioDeviceGroupEhhNSt3__16vectorItNS5_9allocatorItEEEE", 0x57addcL, "3945c2687100091f540000607100111f54000a0191002260aa1503e197ff36deaa1303e097ff37b9f94003e0"),
        Window("guard", "_ZNK9bluetooth8le_audio12CodecManager17ConfigureDataPathE20hci_data_direction_thNSt3__16vectorIhNS3_9allocatorIhEEEE", 0x53350cL, "f90007f8910003e22a1403e02a1303e194000015f94003e0b40000a0"),
        Window("codec_cfg", "_ZZN12_GLOBAL__N_128LeAudioGroupStateMachineImpl37AseStateMachineProcessCodecConfiguredERN9bluetooth8le_audio13client_parser4ascs11ase_rsp_hdrEPNS2_5types3aseEPhtPNS2_18LeAudioDeviceGroupEPNS2_13LeAudioDeviceEENKUlRKNS4_33ase_codec_configured_state_paramsERNS7_17AseQosPreferencesERNS7_19AseQosConfigurationEE_clESH_SJ_SL_", 0x586260L, "6b28213f540000a2394032693400006939403a69350004897900126839400a8839003268f94002a039400681"),    )

    private const val CAVE_ALIGN = 0x100L
    private const val SEGMENT_ALIGN = 0x1000L
    private const val PAGE = 0x4000L
    private const val NOP = 0xd503201fL

    class Analysis(
        /** Template address -> this build's address, for every window instruction and stock branch target in them. */
        val addresses: Map<Long, Long>,
        val rxPhdrIndex: Int,
        val caveVa: Long,
        val caveLen: Int,
        val newSegmentSize: Long,
    )

    /** Function symbols of [elf]: `.dynsym` plus the MiniDebugInfo symtab when present. */
    fun functionSymbols(elf: Elf64): Map<String, Elf64.Symbol> {
        val out = HashMap<String, Elf64.Symbol>()
        fun add(list: List<Elf64.Symbol>) = list.filter { it.isFunction && it.size > 0 && it.value != 0L }.forEach { out.putIfAbsent(it.name, it) }
        elf.section(".dynsym")?.let { add(elf.symbols(it)) }
        elf.section(".gnu_debugdata")?.let { s ->
            val mini = Elf64(XZInputStream(ByteArrayInputStream(elf.sectionData(s))).readBytes())
            mini.section(".symtab")?.let { add(mini.symbols(it)) }
        }
        return out
    }

    /** Finds every window in [stock] and a code cave for a [caveLen]-byte stub. Throws [PatchException] on any mismatch. */
    fun analyze(stock: ByteArray, caveLen: Int): Analysis {
        val elf = Elf64(stock)
        if (elf.machine != Elf64.EM_AARCH64 || elf.type != Elf64.ET_DYN) throw PatchException("libbluetooth_jni.so is not an AArch64 shared object")
        val syms = functionSymbols(elf)
        val addresses = HashMap<Long, Long>()
        fun map(template: Long, actual: Long, what: String) {
            val prev = addresses.putIfAbsent(template, actual)
            if (prev != null && prev != actual) {
                throw PatchException("$what: 0x${template.toString(16)} maps to both 0x${prev.toString(16)} and 0x${actual.toString(16)}")
            }
        }
        for (w in WINDOWS) {
            val f = syms[w.function] ?: throw PatchException("${w.name}: function not found (${w.function.take(60)}…)")
            val hits = mutableListOf<Long>()
            var pc = f.value
            while (pc + 4L * w.words.size <= f.value + f.size) {
                if (w.words.indices.all { i -> (u32(elf, pc + 4L * i) and w.masks[i]) == (w.words[i] and w.masks[i]) }) hits += pc
                pc += 4
            }
            if (hits.size != 1) throw PatchException("${w.name}: ${hits.size} matches in ${w.function.take(60)}…, expected 1")
            val base = hits.single()
            for (i in w.words.indices) {
                val tPc = w.templateVa + 4L * i
                val nPc = base + 4L * i
                map(tPc, nPc, w.name)
                val tTarget = target(w.words[i], tPc) ?: continue
                map(tTarget, target(u32(elf, nPc), nPc)!!, w.name)
            }
        }

        val rxIndex = elf.phdrs.indexOfFirst { it.type == Elf64.PT_LOAD && it.flags == 5 }
        if (rxIndex < 0) throw PatchException("libbluetooth_jni.so has no R+X PT_LOAD")
        val rx = elf.phdrs[rxIndex]
        if (rx.filesz != rx.memsz || (rx.vaddr - rx.offset) % PAGE != 0L) {
            throw PatchException("libbluetooth_jni.so R+X segment has an unexpected layout")
        }
        val caveVa = alignUp(rx.vaddr + rx.filesz, CAVE_ALIGN)
        val newSize = alignUp(caveVa + caveLen - rx.vaddr, SEGMENT_ALIGN)
        val pageEnd = alignUp(rx.vaddr + rx.memsz, PAGE)
        val caveOff = rx.offset + (caveVa - rx.vaddr)
        val nextOff = elf.phdrs.filter { it.type == Elf64.PT_LOAD && it.offset > rx.offset }.minOfOrNull { it.offset } ?: stock.size.toLong()
        if (rx.vaddr + newSize > pageEnd || rx.offset + newSize > nextOff || rx.offset + newSize > stock.size) {
            throw PatchException("libbluetooth_jni.so has no room for the ${caveLen}-byte QLEA stub after its code")
        }
        for (o in (rx.offset + rx.filesz) until rx.offset + newSize) {
            if (stock[o.toInt()] != 0.toByte()) throw PatchException("libbluetooth_jni.so code cave at 0x${caveOff.toString(16)} is not empty")
        }
        return Analysis(addresses, rxIndex, caveVa, caveLen, newSize)
    }

    /**
     * Applies the template [jni] target (profiled `qlea.json`) to [stock], another
     * build. On the template build itself this gives the profiled bytes.
     */
    fun patch(stock: ByteArray, jni: QleaProfile.ElfTarget): ByteArray {
        val cave = jni.edits.singleOrNull { e -> e.before.size >= 64 && e.before.all { it == 0.toByte() } }
            ?: throw PatchException("qlea.json jni has no code cave edit")
        val tCave = cave.offset.toLong()
        val stub = cave.after
        val a = analyze(stock, stub.size)
        val elf = Elf64(stock)
        val out = stock.copyOf()
        val w = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        fun put(va: Long, word: Long) = w.putInt(elf.fileOffset(va, 4), word.toInt())
        fun resolve(t: Long): Long = a.addresses[t] ?: throw PatchException("stub target 0x${t.toString(16)} is not covered by any window")

        // 1. Grow the R+X segment over the cave (template: the edit at the program headers).
        val phOff = (elf.phoff + a.rxPhdrIndex * Elf64.PH_SIZE).toInt()
        w.putLong(phOff + 32, a.newSegmentSize)
        w.putLong(phOff + 40, a.newSegmentSize)

        // 2. The stub, with every branch out of it sent to the matching address in this build.
        val rx = elf.phdrs[a.rxPhdrIndex]
        val caveOff = (rx.offset + (a.caveVa - rx.vaddr)).toInt()
        val sb = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        for (o in stub.indices step 4) {
            val word = sb.getInt(o).toLong() and 0xffffffffL
            val tPc = tCave + o
            val nPc = a.caveVa + o
            val t = target(word, tPc)
            val nw = when {
                t == null -> word
                t in tCave until tCave + stub.size -> {
                    if (isAdrp(word)) throw PatchException("stub adrp into itself at +0x${o.toString(16)}")
                    encode(word, nPc, t - tCave + a.caveVa)
                }
                else -> encode(word, nPc, resolve(t))
            }
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(caveOff + o, nw.toInt())
        }

        // 3. The sites: branches into the stub, and plain instruction replacements.
        for (e in jni.edits) {
            if (e === cave || e.offset < 0x1000) continue // program headers: done in step 1
            if (e.before.size % 4 != 0) throw PatchException("qlea.json jni edit at 0x${e.offset.toString(16)} is not whole instructions")
            val bb = ByteBuffer.wrap(e.before).order(ByteOrder.LITTLE_ENDIAN)
            val ab = ByteBuffer.wrap(e.after).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until e.before.size / 4) {
                val before = bb.getInt(i * 4).toLong() and 0xffffffffL
                val after = ab.getInt(i * 4).toLong() and 0xffffffffL
                if (before == after) continue
                val tPc = e.offset + 4L * i
                val nPc = resolve(tPc)
                val t = target(after, tPc)
                put(nPc, when {
                    t != null && t in tCave until tCave + stub.size -> encode(after, nPc, t - tCave + a.caveVa)
                    t == null -> after
                    else -> throw PatchException("site 0x${tPc.toString(16)} branches outside the stub")
                })
            }
        }
        return out
    }

    // --- AArch64 PC-relative instructions -------------------------------------------------

    private fun isAdrp(w: Long) = w and 0x9f000000L == 0x90000000L

    /** Mask keeping everything but the PC-relative immediate, or null if [w] is not PC-relative. */
    internal fun pcRelMask(w: Long): Long? = when {
        w and 0x7c000000L == 0x14000000L -> 0xfc000000L // b, bl
        w and 0xff000010L == 0x54000000L -> 0xff00001fL // b.cond
        w and 0x7e000000L == 0x34000000L -> 0xff00001fL // cbz, cbnz
        w and 0x7e000000L == 0x36000000L -> 0xfff8001fL // tbz, tbnz
        w and 0x1f000000L == 0x10000000L -> 0x9f00001fL // adr, adrp
        w and 0x3b000000L == 0x18000000L -> 0xff00001fL // ldr (literal)
        else -> null
    }

    /** Comparison masks: PC-relative immediates and the page offsets (add/ldr #lo12) that use an earlier adrp register are free. */
    internal fun masksOf(words: LongArray): LongArray {
        val adrpRegs = HashSet<Int>()
        return LongArray(words.size) { i ->
            val w = words[i]
            pcRelMask(w)?.also { if (isAdrp(w)) adrpRegs += (w and 0x1f).toInt() } ?: run {
                val rn = ((w shr 5) and 0x1f).toInt()
                val lo12 = w and 0xffc00000L == 0x91000000L || w and 0xbfc00000L == 0xb9400000L
                if (rn in adrpRegs && lo12) 0xffc003ffL else 0xffffffffL
            }
        }
    }

    /** Where a PC-relative instruction at [pc] points (the page for adrp), or null. */
    internal fun target(w: Long, pc: Long): Long? = when {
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
    internal fun encode(w: Long, pc: Long, to: Long): Long {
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
    private fun alignUp(v: Long, a: Long): Long = (v + a - 1) / a * a
    private fun u32(elf: Elf64, va: Long): Long = elf.u32(elf.fileOffset(va, 4))
}
