// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Minimal APK (zip) rewriter: copies every entry's compressed bytes as they
 * are, in the original order, and replaces chosen entries with stored data.
 * Stored entries are aligned like `zipalign -P 16 4` (4 bytes, .so files
 * 16 KB) with an 0xd935 alignment extra field. The APK signing block is
 * dropped, as apktool's rebuild did; the old module mounted APKs built that
 * way and the system loaded them.
 */
object ApkRewriter {
    private const val LOCAL = 0x04034b50
    private const val CENTRAL = 0x02014b50
    private const val END = 0x06054b50
    private const val ALIGN_EXTRA = 0xd935

    class Entry(
        val name: String, val flags: Int, val method: Int, val time: Int, val crc: Int,
        val compressedSize: Long, val size: Long, val localOffset: Long,
        val centralExtra: ByteArray, val comment: ByteArray, val central: ByteArray,
    )

    private fun buf(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    fun entries(zip: ByteArray): List<Entry> {
        val b = buf(zip)
        val minEnd = maxOf(0, zip.size - 65557)
        var end = zip.size - 22
        while (end >= minEnd) {
            if (b.getInt(end) == END) {
                val commentLen = b.getShort(end + 20).toInt() and 0xffff
                if (end + 22 + commentLen == zip.size) break
            }
            end--
        }
        require(end >= minEnd) { "not a zip file" }
        val count = b.getShort(end + 10).toInt() and 0xffff
        var p = b.getInt(end + 16).toLong() and 0xffffffffL
        require(count != 0xffff && p != 0xffffffffL) { "zip64 is not supported" }
        return List(count) {
            require(p >= 0 && p + 46 <= zip.size) { "truncated central directory" }
            val o = p.toInt()
            require(b.getInt(o) == CENTRAL) { "bad central directory" }
            val nameLen = b.getShort(o + 28).toInt() and 0xffff
            val extraLen = b.getShort(o + 30).toInt() and 0xffff
            val commentLen = b.getShort(o + 32).toInt() and 0xffff
            val entryEnd = p + 46L + nameLen + extraLen + commentLen
            require(entryEnd <= zip.size) { "truncated central directory entry" }
            val name = String(zip, o + 46, nameLen, Charsets.UTF_8)
            val e = Entry(
                name = name,
                flags = b.getShort(o + 8).toInt() and 0xffff,
                method = b.getShort(o + 10).toInt() and 0xffff,
                time = b.getInt(o + 12),
                crc = b.getInt(o + 16),
                compressedSize = b.getInt(o + 20).toLong() and 0xffffffffL,
                size = b.getInt(o + 24).toLong() and 0xffffffffL,
                localOffset = b.getInt(o + 42).toLong() and 0xffffffffL,
                centralExtra = zip.copyOfRange(o + 46 + nameLen, o + 46 + nameLen + extraLen),
                comment = zip.copyOfRange(o + 46 + nameLen + extraLen, o + 46 + nameLen + extraLen + commentLen),
                central = zip.copyOfRange(o, o + 46),
            )
            require(e.compressedSize != 0xffffffffL && e.size != 0xffffffffL && e.localOffset != 0xffffffffL) {
                "zip64 is not supported"
            }
            require(e.compressedSize <= Int.MAX_VALUE && e.size <= Int.MAX_VALUE && e.localOffset <= Int.MAX_VALUE) {
                "${e.name}: entry size or offset exceeds 2 GB"
            }
            p = entryEnd
            e
        }
    }

    private fun dataOffset(zip: ByteArray, e: Entry): Int {
        val b = buf(zip)
        require(e.localOffset >= 0 && e.localOffset + 30 <= zip.size) { "truncated local header for ${e.name}" }
        val o = e.localOffset.toInt()
        require(b.getInt(o) == LOCAL) { "bad local header for ${e.name}" }
        val nameLen = b.getShort(o + 26).toInt() and 0xffff
        val extraLen = b.getShort(o + 28).toInt() and 0xffff
        val dataOff = e.localOffset + 30L + nameLen + extraLen
        require(dataOff <= zip.size && e.compressedSize <= zip.size - dataOff) {
            "truncated entry data for ${e.name}"
        }
        return dataOff.toInt()
    }

    /** Uncompressed contents of [name]. */
    fun read(zip: ByteArray, name: String): ByteArray {
        val e = entries(zip).firstOrNull { it.name == name } ?: throw PatchException("$name is not in the APK")
        val off = dataOffset(zip, e)
        val data = zip.copyOfRange(off, off + e.compressedSize.toInt())
        val out = when (e.method) {
            0 -> {
                require(e.compressedSize == e.size) { "$name: stored size mismatch" }
                data
            }
            8 -> {
                val inf = Inflater(true)
                try {
                    inf.setInput(data)
                    val inflated = ByteArray(e.size.toInt())
                    var n = 0
                    while (n < inflated.size && !inf.finished()) {
                        val r = inf.inflate(inflated, n, inflated.size - n)
                        if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break
                        n += r
                    }
                    require(n == inflated.size) { "$name: short inflate" }
                    inflated
                } catch (ex: DataFormatException) {
                    throw PatchException("$name: corrupt deflate stream: ${ex.message}")
                } finally {
                    inf.end()
                }
            }
            else -> throw PatchException("$name: compression method ${e.method}")
        }
        val crc = CRC32().apply { update(out) }.value.toInt()
        require(crc == e.crc) { "$name: CRC32 mismatch" }
        return out
    }

    fun rewrite(zip: ByteArray, replace: Map<String, ByteArray>): ByteArray {
        val list = entries(zip)
        require(replace.keys.all { k -> list.any { it.name == k } }) { "replaced entry missing" }
        val out = ByteArrayOutputStream(zip.size + replace.values.sumOf { it.size })
        val central = ByteArrayOutputStream()
        for (e in list) {
            val newData = replace[e.name]
            val data: ByteArray
            val method: Int
            val crc: Int
            val size: Long
            if (newData != null) {
                data = newData; method = 0; size = newData.size.toLong()
                crc = CRC32().apply { update(newData) }.value.toInt()
            } else {
                val off = dataOffset(zip, e)
                data = zip.copyOfRange(off, off + e.compressedSize.toInt())
                method = e.method; crc = e.crc; size = e.size
            }
            val flags = e.flags and 0x0008.inv() // sizes are in the local header now
            val nameBytes = e.name.toByteArray(Charsets.UTF_8)
            val offset = out.size().toLong()
            var extra = ByteArray(0)
            if (method == 0) {
                val align = if (e.name.endsWith(".so")) 16384 else 4
                val start = offset + 30 + nameBytes.size
                val pad = ((align - (start + 6) % align) % align).toInt()
                extra = ByteArray(6 + pad).also {
                    buf(it).putShort(ALIGN_EXTRA.toShort()).putShort((2 + pad).toShort()).putShort(align.toShort())
                }
            }
            val local = buf(ByteArray(30))
            local.putInt(LOCAL).putShort(20).putShort(flags.toShort()).putShort(method.toShort()).putInt(e.time)
                .putInt(crc).putInt(data.size).putInt(size.toInt())
                .putShort(nameBytes.size.toShort()).putShort(extra.size.toShort())
            out.write(local.array()); out.write(nameBytes); out.write(extra); out.write(data)

            val c = buf(e.central.copyOf())
            c.putShort(8, flags.toShort()).putShort(10, method.toShort()).putInt(16, crc)
                .putInt(20, data.size).putInt(24, size.toInt()).putInt(42, offset.toInt())
            central.write(c.array()); central.write(nameBytes); central.write(e.centralExtra); central.write(e.comment)
        }
        val cdOffset = out.size()
        val cd = central.toByteArray()
        require(list.size < 0xffff) { "APK has too many ZIP32 entries (${list.size})" }
        out.write(cd)
        val end = buf(ByteArray(22))
        end.putInt(END).putShort(0).putShort(0).putShort(list.size.toShort()).putShort(list.size.toShort())
            .putInt(cd.size).putInt(cdOffset).putShort(0)
        out.write(end.array())
        return out.toByteArray()
    }
}
