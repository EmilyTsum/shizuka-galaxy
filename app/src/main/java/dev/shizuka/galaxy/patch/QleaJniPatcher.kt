// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ports the QLEA V2 hooks in `libbluetooth_jni.so` from the profiled build (the
 * template: SM-S931Z DZIF, `native/qlea/samsung-dzif/btjni_hook.S`) to another
 * build of the same Bluetooth stack, such as another Snapdragon Galaxy model or an
 * OTA, without its offsets.
 *
 * Each hook site, resume point and stock branch target the stub uses lies in one of
 * [WINDOWS] ([SignatureMap]). Matching every window gives the template-to-build
 * address map; the template stub (the 1500-byte cave edit in `qlea.json`) and the
 * site branches are then re-encoded through it.
 *
 * Register allocation, struct offsets and stack layout are compared, not adapted:
 * a build that differs there fails to match and the feature stays unsupported.
 */
object QleaJniPatcher {
    /** Generated from the DZIF stock build; each matches exactly once in its function there. */
    val WINDOWS = listOf(
        SignatureMap.Window("core", "_ZNK9bluetooth8le_audio5types13LeAudioLtvMap20GetAsCoreCodecConfigEv", 0x565468L, "d503233ff800865ed10303ffa9067bfda9076ffc"),
        SignatureMap.Window("interval", "_ZNK9bluetooth8le_audio5types18CodecConfigSetting17GetDataIntervalUsEv", 0x565cacL, "d503233ff800865ed10243ffa9067bfdf9003bf5"),
        SignatureMap.Window("bps", "_ZNK9bluetooth8le_audio5types18CodecConfigSetting16GetBitsPerSampleEv", 0x565e24L, "d503233ff800865ed10203ffa9067bfdf9003bf3"),
        SignatureMap.Window("pac", "_ZN9bluetooth8le_audio5utils28GetConfigurationSupportedPacERKNSt3__16vectorINS2_5tupleIJNS0_5types8hdl_pairENS3_INS5_13acs_ac_recordENS2_9allocatorIS7_EEEEEEENS8_ISB_EEEERKNS5_18CodecConfigSettingE", 0x56e8fcL, "f81b03b79423c009394002887100191f54001181f9400f28b50001a8"),
        SignatureMap.Window("pac_accept", "_ZN9bluetooth8le_audio5utils28GetConfigurationSupportedPacERKNSt3__16vectorINS2_5tupleIJNS0_5types8hdl_pairENS3_INS5_13acs_ac_recordENS2_9allocatorIS7_EEEEEEENS8_ISB_EEEERKNS5_18CodecConfigSettingE", 0x56eef4L, "9423be8caa1f03f9f9400be8f9401508f85f03a9eb09011f54000181"),
        SignatureMap.Window("offload", "_ZN9bluetooth8le_audio12CodecManager5StartERKNSt3__16vectorINS0_23btle_audio_codec_configENS2_9allocatorIS4_EEEE", 0x52d61cL, "a9405a9714000002910b82f7eb1602ff54ffff00394123887100191f54ffff61394122e87100191f54ffff0191014380"),
        SignatureMap.Window("offload_match", "_ZN9bluetooth8le_audio12CodecManager5StartERKNSt3__16vectorINS0_23btle_audio_codec_configENS2_9allocatorIS4_EEEE", 0x52d6e8L, "54fff9e10a09032835fff9a8f9403be891000508f9003be8"),
        SignatureMap.Window("fd_fwd", "_GLOBAL__sub_I_le_audio_types.cc", 0x56d1a8L, "528005009423d4f5d2800028a9007c1ff2c4e208f9000815f801c008f90002c0f9400288f9400108b4000088f9000288f94002c114000002aa0003e1f940068097fa9248f9400a8891000508f9000a88f00049a1d503201f10df44e0f9474821"),
        SignatureMap.Window("fd_rev", "_GLOBAL__sub_I_le_audio_types.cc", 0x56d2acL, "528005009423d4b4d284e208a9007c1ff2c00028f9000813f801c008f90002a0f9400288f9400108b4000088f9000288f94002a114000002aa0003e1f940068097fa9207f9400a8891000508f9000a88f00049a1d503201f10fc94a0f9475021"),
        SignatureMap.Window("enable_sz", "_ZN9bluetooth8le_audio13client_parser4ascs19PrepareAseCtpEnableERKNSt3__16vectorINS2_10ctp_enableENS3_9allocatorIS5_EEEERNS4_IhNS6_IhEEEE", 0x527040L, "110009597108073f54000642a940a90bcb0b014af104015f540007e2910081080b0a0339eb09011f54fffee1"),
        SignatureMap.Window("enable_md", "_ZN9bluetooth8le_audio13client_parser4ascs19PrepareAseCtpEnableERKNSt3__16vectorINS2_10ctp_enableENS3_9allocatorIS5_EEEERNS4_IhNS6_IhEEEE", 0x527290L, "394002a839000308b94012a8b9400aa94b0901083900070891000b18a940a2a0cb000101"),
        SignatureMap.Window("enable_app", "_ZN9bluetooth8le_audio13client_parser4ascs19PrepareAseCtpEnableERKNSt3__16vectorINS2_10ctp_enableENS3_9allocatorIS5_EEEERNS4_IhNS6_IhEEEE", 0x5272c0L, "38286b0991000508a940a6a0cb000121eb21411f54ffff438b080318910023e8941fc27e"),
        SignatureMap.Window("inject", "_ZN12_GLOBAL__N_128LeAudioGroupStateMachineImpl26ProcessHciNotifOnCigCreateEPN9bluetooth8le_audio18LeAudioDeviceGroupEhhNSt3__16vectorItNS5_9allocatorItEEEE", 0x57addcL, "3945c2687100091f540000607100111f54000a0191002260aa1503e197ff36deaa1303e097ff37b9f94003e0"),
        SignatureMap.Window("guard", "_ZNK9bluetooth8le_audio12CodecManager17ConfigureDataPathE20hci_data_direction_thNSt3__16vectorIhNS3_9allocatorIhEEEE", 0x53350cL, "f90007f8910003e22a1403e02a1303e194000015f94003e0b40000a0"),
        SignatureMap.Window("codec_cfg", "_ZZN12_GLOBAL__N_128LeAudioGroupStateMachineImpl37AseStateMachineProcessCodecConfiguredERN9bluetooth8le_audio13client_parser4ascs11ase_rsp_hdrEPNS2_5types3aseEPhtPNS2_18LeAudioDeviceGroupEPNS2_13LeAudioDeviceEENKUlRKNS4_33ase_codec_configured_state_paramsERNS7_17AseQosPreferencesERNS7_19AseQosConfigurationEE_clESH_SJ_SL_", 0x586260L, "6b28213f540000a2394032693400006939403a69350004897900126839400a8839003268f94002a039400681"),
        // The status-only Create CIS callback gets length 1 from this stack but asserts 2 (AOSP's length); the edit makes that b.eq a b.
        SignatureMap.Window("cis_status", "_ZN9bluetooth3hci11iso_manager8iso_impl23on_status_establish_cisENS1_20cis_establish_paramsEPht", 0xa02590L, "12003c68aa0203f4f90007e9aa0103f5aa0003f3f9401529910403f77100091f90ffb17c9102c39cf81e83a9540002e0"),
        // Translate 0x2062 (Set CIG Parameters) -> 0x2063 (Set CIG Parameters Test, FT=2, NSE=3) for 7.5 ms LC3 low-latency streams.
        SignatureMap.Window("cig_params", "_Z29btsnd_hcic_ble_set_cig_paramshjjhhhtthPK11EXT_CIS_CFGN4base12OnceCallbackIFvPhtEEE", 0xa79c9cL, "910143e1910063e352840c40f9400be2f900027ff9001688f9000ff497feb9cb"),
    )

    /** Direct symbol-to-template-VA anchors resolved from .dynsym / .gnu_debugdata without needing a code window. */
    val DIRECT_SYMBOLS = listOf(
        0x00df51b8L to "_Z22osi_property_get_int32PKci",
    )

    private const val CAVE_ALIGN = 0x100L
    private const val SEGMENT_ALIGN = 0x1000L
    private const val MIN_PAGE = 0x1000L
    private const val MAX_PAGE = 0x4000L

    class Analysis(
        /** Template address -> this build's address, for every window instruction and stock branch target in them. */
        val addresses: Map<Long, Long>,
        val rxPhdrIndex: Int,
        val caveVa: Long,
        val caveLen: Int,
        val newSegmentSize: Long,
        val covered: Set<Long> = emptySet(),
    )

    /** Finds every window in [stock] and a code cave for a [caveLen]-byte stub. Throws [PatchException] on any mismatch. */
    fun analyze(stock: ByteArray, caveLen: Int): Analysis {
        require(caveLen > 0 && caveLen % 4 == 0) { "QLEA stub size ($caveLen) must be a positive multiple of 4" }
        val elf = Elf64(stock)
        if (elf.machine != Elf64.EM_AARCH64 || elf.type != Elf64.ET_DYN) throw PatchException("libbluetooth_jni.so is not an AArch64 shared object")
        val syms = SignatureMap.functionSymbols(elf)
        val m = SignatureMap.match(elf, WINDOWS, syms)
        val addresses = HashMap(m.addresses)
        for ((templateVa, symName) in DIRECT_SYMBOLS) {
            val sym = syms[symName] ?: throw PatchException("direct symbol not found: $symName")
            val prev = addresses.putIfAbsent(templateVa, sym.value)
            if (prev != null && prev != sym.value) {
                throw PatchException("direct symbol $symName: 0x${templateVa.toString(16)} maps to both 0x${prev.toString(16)} and 0x${sym.value.toString(16)}")
            }
        }

        val rxIndex = elf.phdrs.indexOfFirst { it.type == Elf64.PT_LOAD && it.flags == 5 }
        if (rxIndex < 0) throw PatchException("libbluetooth_jni.so has no R+X PT_LOAD")
        val rx = elf.phdrs[rxIndex]
        val page = rx.align.takeIf { it in MIN_PAGE..MAX_PAGE && (it and (it - 1L)) == 0L } ?: MIN_PAGE
        if (rx.filesz != rx.memsz || (rx.vaddr - rx.offset) % page != 0L) {
            throw PatchException("libbluetooth_jni.so R+X segment has an unexpected layout")
        }
        val caveVa = alignUp(rx.vaddr + rx.filesz, CAVE_ALIGN)
        val newSize = alignUp(caveVa + caveLen - rx.vaddr, SEGMENT_ALIGN)
        val pageEnd = alignUp(rx.vaddr + rx.memsz, page)
        val caveOff = rx.offset + (caveVa - rx.vaddr)
        val nextOff = elf.phdrs.filter { it.type == Elf64.PT_LOAD && it.offset > rx.offset }.minOfOrNull { it.offset } ?: stock.size.toLong()
        val nextVa = elf.phdrs.filter { it.type == Elf64.PT_LOAD && it.vaddr > rx.vaddr }.minOfOrNull { it.vaddr } ?: Long.MAX_VALUE
        if (rx.vaddr + newSize > pageEnd || rx.vaddr + newSize > nextVa || rx.offset + newSize > nextOff || rx.offset + newSize > stock.size) {
            throw PatchException("libbluetooth_jni.so has no room for the ${caveLen}-byte QLEA stub after its code")
        }
        for (o in (rx.offset + rx.filesz) until rx.offset + newSize) {
            if (stock[o.toInt()] != 0.toByte()) throw PatchException("libbluetooth_jni.so code cave at 0x${caveOff.toString(16)} is not empty")
        }
        return Analysis(addresses, rxIndex, caveVa, caveLen, newSize, m.covered)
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
        require(stub.size % 4 == 0) { "qlea.json jni stub size (${stub.size}) is not a multiple of 4" }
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
            val t = A64.target(word, tPc)
            val nw = when {
                t == null -> word
                t in tCave until tCave + stub.size -> {
                    if (A64.isAdrp(word)) throw PatchException("stub adrp into itself at +0x${o.toString(16)}")
                    A64.encode(word, nPc, t - tCave + a.caveVa)
                }
                else -> A64.encode(word, nPc, resolve(t))
            }
            w.putInt(caveOff + o, nw.toInt())
        }

        // 3. The sites: branches into the stub or within the library, and plain instruction replacements.
        for (e in jni.edits) {
            if (e === cave || e.offset < 0x1000) continue // program headers: done in step 1
            if (e.before.size % 4 != 0) throw PatchException("qlea.json jni edit at 0x${e.offset.toString(16)} is not whole instructions")
            val bb = ByteBuffer.wrap(e.before).order(ByteOrder.LITTLE_ENDIAN)
            val ab = ByteBuffer.wrap(e.after).order(ByteOrder.LITTLE_ENDIAN)
            val count = e.before.size / 4
            val beforeWords = LongArray(count) { i -> bb.getInt(i * 4).toLong() and 0xffffffffL }
            val masks = A64.masksOf(beforeWords)
            for (i in 0 until count) {
                val before = beforeWords[i]
                val after = ab.getInt(i * 4).toLong() and 0xffffffffL
                if (before == after) continue
                val tPc = e.offset + 4L * i
                if (tPc !in a.covered) throw PatchException("qlea.json jni edit at 0x${tPc.toString(16)} is not covered by any window")
                val nPc = resolve(tPc)
                val stockWord = elf.u32(elf.fileOffset(nPc, 4))
                if ((stockWord and masks[i]) != (before and masks[i])) {
                    throw PatchException("qlea.json jni edit at 0x${tPc.toString(16)}: stock bytes differ from template")
                }
                val t = A64.target(after, tPc)
                put(nPc, when {
                    t != null && t in tCave until tCave + stub.size -> A64.encode(after, nPc, t - tCave + a.caveVa)
                    t == null -> after
                    else -> A64.encode(after, nPc, resolve(t))
                })
            }
        }
        Elf64.validateLoads(out)
        return out
    }

    private fun alignUp(v: Long, a: Long): Long = (v + a - 1) / a * a
}
