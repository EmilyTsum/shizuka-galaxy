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
     * Enables Qualcomm High Speed (QHS) in any Hamilton-family TLV NVM by
     * patching Tag 161 byte 0 (set bit 0: 0x02 -> 0x03) and Tag 162 byte 0
     * (0x00 -> 0x01), without relying on hardcoded byte offsets.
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
        val next161 = cur161 or 0x01
        val next162 = if (cur162 == 0) 0x01 else cur162
        if (next161 == cur161 && next162 == cur162) {
            throw PatchException("NVM already has QHS enabled")
        }
        out[t161.valueOffset] = next161.toByte()
        out[t162.valueOffset] = next162.toByte()
        return out
    }
}
