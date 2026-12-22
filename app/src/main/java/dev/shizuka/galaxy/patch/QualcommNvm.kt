// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Qualcomm Bluetooth controller TLV NVM parser and patcher.
 *
 * Format: 1 type byte + 3-byte little-endian body length, followed by entries of
 * `<tag u16, len u16, ptr u32, flags u32, value[len]>`.
 */
object QualcommNvm {
    const val TAG_QHS_CAP = 161
    const val TAG_QHS_ENABLE = 162
    const val TAG_ISO_QHS_FT = 248

    class Entry(
        val tag: Int,
        val headerOffset: Int,
        val valueOffset: Int,
        val valueLen: Int,
        val raw: ByteArray,
    )

    fun entries(d: ByteArray): List<Entry> {
        if (d.size < 4) throw PatchException("NVM too short")
        val bodyLen = (d[1].toInt() and 0xff) or ((d[2].toInt() and 0xff) shl 8) or ((d[3].toInt() and 0xff) shl 16)
        if (bodyLen != d.size - 4) throw PatchException("NVM length ${d.size - 4} does not match its header $bodyLen")
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val out = mutableListOf<Entry>()
        var o = 4
        while (o < d.size) {
            if (o + 12 > d.size) throw PatchException("NVM entry header cut off at $o")
            val tag = b.getShort(o).toInt() and 0xffff
            val len = b.getShort(o + 2).toInt() and 0xffff
            if (o + 12 + len > d.size) throw PatchException("NVM tag $tag cut off at $o")
            out += Entry(tag, o, o + 12, len, d.copyOfRange(o, o + 12 + len))
            o += 12 + len
        }
        return out
    }

    /** Appends every stock entry whose tag is absent from [source], preserving stock order. */
    fun merge(stock: ByteArray, source: ByteArray): ByteArray = mergeBoard(stock, stock, source)

    /**
     * Merges [source] onto [stock], a board-revision NVM (e.g. `hmtnv20.b20`) whose
     * sibling [reference] (e.g. `hmtnv20.b39`) is the board [source] was made for.
     *
     * Tags whose entries differ between [stock] and [reference] are this board's own
     * calibration, so they keep [stock]'s entry (or stay absent if [stock] lacks them)
     * instead of taking [source]'s. Every other tag comes from [source], and stock tags
     * [source] lacks are appended as in [merge]. QHS tags always come from [source].
     * With [stock] == [reference] this is exactly [merge].
     */
    fun mergeBoard(stock: ByteArray, reference: ByteArray, source: ByteArray): ByteArray {
        val src = entries(source)
        val stockList = entries(stock)
        if (stock[0] != reference[0]) {
            throw PatchException("NVM type mismatch (stock=${stock[0].toInt() and 0xff}, ref=${reference[0].toInt() and 0xff})")
        }
        // A tag may repeat, so compare every entry carrying it.
        val own = stockList.groupBy { it.tag }
        val ref = entries(reference).groupBy { it.tag }
        fun same(a: List<Entry>?, b: List<Entry>?) =
            a.orEmpty().size == b.orEmpty().size && a.orEmpty().zip(b.orEmpty()).all { (x, y) -> x.raw contentEquals y.raw }
        val boardTags = (own.keys + ref.keys).filter { tag ->
            tag != TAG_QHS_CAP && tag != TAG_QHS_ENABLE && !same(own[tag], ref[tag])
        }.toSet()
        val have = src.map { it.tag }.toSet()
        val written = mutableSetOf<Int>()
        val body = ByteArrayOutputStream()
        for (e in src) {
            if (e.tag !in boardTags) body.write(e.raw)
            else if (written.add(e.tag)) own[e.tag]?.forEach { body.write(it.raw) }
        }
        for (e in stockList) if (e.tag !in have) body.write(e.raw)
        val n = body.size()
        if (n >= 1 shl 24) throw PatchException("merged NVM too large")
        return byteArrayOf(source[0], n.toByte(), (n shr 8).toByte(), (n shr 16).toByte()) + body.toByteArray()
    }

    /**
     * Enables Qualcomm High Speed (QHS) in a Qualcomm TLV NVM by patching
     * Tag 161 byte 0 to 0x03 (Hamilton stock 0x02, Ganges stock 0x00) and
     * Tag 162 byte 0 to 0x01 (stock 0x00), without relying on hardcoded byte offsets.
     */
    fun enableQhs(stock: ByteArray): ByteArray {
        val list = entries(stock)
        val t161 = list.firstOrNull { it.tag == TAG_QHS_CAP && it.valueLen >= 1 }
            ?: throw PatchException("NVM has no QHS capability tag ($TAG_QHS_CAP)")
        val t162 = list.firstOrNull { it.tag == TAG_QHS_ENABLE && it.valueLen >= 1 }
            ?: throw PatchException("NVM has no QHS enable tag ($TAG_QHS_ENABLE)")
        val out = stock.copyOf()
        val cur161 = out[t161.valueOffset].toInt() and 0xff
        val cur162 = out[t162.valueOffset].toInt() and 0xff
        // Hamilton ships 0x02 (bit 1 set) and enabling adds bit 0 -> 0x03.
        // Ganges ships 0x00 and uses the same enabled value 0x03 (both low bits).
        val next161 = if (cur161 in 0x00..0x03) 0x03 else cur161 or 0x01
        val next162 = if (cur162 == 0) 0x01 else cur162
        if (next161 == cur161 && next162 == cur162) {
            throw PatchException("NVM already has QHS enabled")
        }
        out[t161.valueOffset] = next161.toByte()
        out[t162.valueOffset] = next162.toByte()
        return out
    }

    /**
     * Applies QHS6 / ISO flush-timeout (FT=7), Max_PDU, and PER tuning to a Hamilton-family TLV NVM:
     * - Tag 248 (ISO / QHS FT table, length >= 0x4c):
     *   - Raises Entry 0 (+0x20/+0x21) and Entry 1 (+0x4a/+0x4b) max_ft / nominal_ft from 0x05 to 0x07
     *     (live latency profiles override Tag 248 at runtime between FT=7 / 5 / 2 / 1 via HCI 0xFC0B).
     *   - Lowers Entry 1 Max_PDU(QHS6) at +0x2a..+0x2d (u32 LE) from 982 (0x03d6) to 856 (0x0358):
     *     856 B (1,712 B/ch ≈ 1,826 kbps stereo) frees 1,869–2,109 µs (2.99–3.37 slots) across
     *     Hamilton FW's eClk/sClk anchor phases, clearing the 3-slot (1,875 µs) cliff that caused
     *     intermittent 1/3 drop walls at 880 B.
     * - Tag 161 (+0x6c..+0x6d, length >= 0x6e) and Tag 162 (+0x44..+0x45, length >= 0x46):
     *   raises QHS6 PER step-down threshold from 1670 (16.7%) to 2500 (25.0%) uint16 LE.
     *
     * Pure, length-preserving, bounds-checked, and idempotent.
     */
    fun tuneQhsIso(nvm: ByteArray): ByteArray {
        val list = entries(nvm)
        val out = nvm.copyOf()
        for (e in list) {
            when (e.tag) {
                TAG_ISO_QHS_FT -> if (e.valueLen >= 0x4c) {
                    for (rel in intArrayOf(0x20, 0x21, 0x4a, 0x4b)) {
                        val idx = e.valueOffset + rel
                        if (out[idx] == 0x05.toByte()) out[idx] = 0x07.toByte()
                    }
                    // Entry 1 Max_PDU(QHS6): 982 -> 856 B (1,712 B/ch ≈ 1,826 kbps stereo; clears 3-slot 1,875 µs eClk/sClk margin).
                    patchU32Le(out, e.valueOffset + 0x2a, 982, 856)
                }
                TAG_QHS_CAP -> if (e.valueLen >= 0x6e) {
                    patchU16Le(out, e.valueOffset + 0x6c, 1670, 2500)
                }
                TAG_QHS_ENABLE -> if (e.valueLen >= 0x46) {
                    patchU16Le(out, e.valueOffset + 0x44, 1670, 2500)
                }
            }
        }
        return out
    }

    private fun patchU16Le(buf: ByteArray, offset: Int, expected: Int, replacement: Int) {
        val cur = (buf[offset].toInt() and 0xff) or ((buf[offset + 1].toInt() and 0xff) shl 8)
        if (cur == expected) {
            buf[offset] = (replacement and 0xff).toByte()
            buf[offset + 1] = ((replacement ushr 8) and 0xff).toByte()
        }
    }

    private fun patchU32Le(buf: ByteArray, offset: Int, expected: Int, replacement: Int) {
        val cur = (buf[offset].toInt() and 0xff) or
            ((buf[offset + 1].toInt() and 0xff) shl 8) or
            ((buf[offset + 2].toInt() and 0xff) shl 16) or
            ((buf[offset + 3].toInt() and 0xff) shl 24)
        if (cur == expected) {
            buf[offset] = (replacement and 0xff).toByte()
            buf[offset + 1] = ((replacement ushr 8) and 0xff).toByte()
            buf[offset + 2] = ((replacement ushr 16) and 0xff).toByte()
            buf[offset + 3] = ((replacement ushr 24) and 0xff).toByte()
        }
    }
}
