// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

/**
 * profiles/<id>/controller-fw.json: another phone's Bluetooth controller
 * firmware for the same chip, and how to fit its NVM to this board.
 *
 * The NVM is a list of tagged entries. The merged NVM is the source NVM with
 * every entry of a tag only the stock NVM has (board-specific settings)
 * appended, in stock order. Tags both files have keep the source's value:
 * replacing some of them with the stock value makes the firmware reject the
 * NVM (NVM_LENGTH_ERROR on tags whose length changed between patches).
 */
data class ControllerFwProfile(
    val sourceName: String,
    val sourceDir: String,
    val firmware: Replaced,
    val nvm: Replaced,
    val mergedNvmSha256: String,
    val build: String,
    val socProperty: String,
    val socValue: String,
    val halService: String,
    val ocf: Int,
    val qhsByte: Int,
    val qhsMask: Int,
    val alternatives: List<SourceSet> = emptyList(),
) {
    /** One replaced file: [target] on the device, [source] the user's copy in [sourceDir]. */
    data class Replaced(val target: String, val stockSha256: String, val source: String, val sourceSha256: String)

    /** One matched (firmware, NVM) release pair; never mix firmware from one build with NVM from another. */
    data class SourceSet(
        val sourceName: String,
        val build: String,
        val firmwareSha256: String,
        val nvmSha256: String,
        val mergedNvmSha256: String,
    )

    /** All accepted (firmware, NVM) pairs, primary first. */
    val sources: List<SourceSet>
        get() = listOf(SourceSet(sourceName, build, firmware.sourceSha256, nvm.sourceSha256, mergedNvmSha256)) + alternatives

    /** Finds the profiled release pair matching both [fwSha256] and [nvmSha256], or null. */
    fun matchSources(fwSha256: String, nvmSha256: String): SourceSet? =
        sources.firstOrNull { it.firmwareSha256 == fwSha256 && it.nvmSha256 == nvmSha256 }

    /** The NVM to mount: [source] fitted with [stock]'s board tags. Throws if either is not a profiled file. */
    fun mergeNvm(stock: ByteArray, source: ByteArray): ByteArray {
        if (sha256(stock) != nvm.stockSha256) throw PatchException("${nvm.target} is not the profiled NVM")
        val srcSha = sha256(source)
        val matched = sources.firstOrNull { it.nvmSha256 == srcSha }
            ?: throw PatchException("${nvm.source} is not a profiled NVM")
        val out = merge(stock, source)
        if (sha256(out) != matched.mergedNvmSha256) throw PatchException("merged NVM does not match the profile")
        return out
    }

    /** Whether the controller reports QHS in its feature bits (vendor command [ocf]); null if the reply is not the feature list. */
    fun qhsOn(reply: ByteArray): Boolean? {
        val valid = reply.size == 10 && reply[0].toInt() == 0 && reply[1].toInt() == 25 && reply[2].toInt() == 0 &&
            reply[3].toInt() == 1 && reply[4].toInt() == 0
        if (!valid) return null
        return reply[5 + qhsByte].toInt() and qhsMask == qhsMask
    }

    companion object {
        fun parse(text: String): ControllerFwProfile {
            val j = JSONObject(text)
            require(j.getInt("schema") == 1) { "unsupported controller-fw profile schema" }
            val src = j.getJSONObject("source")
            val fw = j.getJSONObject("firmware")
            val nv = j.getJSONObject("nvm")
            val soc = j.getJSONObject("soc")
            val cf = j.getJSONObject("controller_features")
            val altsJson = j.optJSONArray("alternatives")
            val alts = if (altsJson == null) emptyList() else List(altsJson.length()) { i ->
                val a = altsJson.getJSONObject(i)
                SourceSet(
                    sourceName = a.getString("source_name"),
                    build = a.optString("build"),
                    firmwareSha256 = a.getString("firmware_source_sha256"),
                    nvmSha256 = a.getString("nvm_source_sha256"),
                    mergedNvmSha256 = a.getString("nvm_merged_sha256"),
                )
            }
            fun file(o: JSONObject) =
                Replaced(o.getString("target"), o.getString("stock_sha256"), o.getString("source"), o.getString("source_sha256"))
            return ControllerFwProfile(
                sourceName = src.getString("name"),
                sourceDir = src.getString("dir"),
                firmware = file(fw),
                nvm = file(nv),
                mergedNvmSha256 = nv.getString("merged_sha256"),
                build = fw.optString("build"),
                socProperty = soc.getString("property"),
                socValue = soc.getString("value"),
                halService = j.getString("hal_service"),
                ocf = cf.getInt("ocf"),
                qhsByte = cf.getInt("qhs_byte"),
                qhsMask = cf.getString("qhs_mask").toInt(16),
                alternatives = alts,
            )
        }

        private class Entry(val tag: Int, val raw: ByteArray)

        /** Entries of a Qualcomm NVM: 1 type byte, 3-byte body length, then <tag u16, len u16, ptr u32, flags u32, value>. */
        private fun entries(d: ByteArray): List<Entry> {
            if (d.size < 4) throw PatchException("NVM too short")
            val bodyLen = (d[1].toInt() and 0xff) or (d[2].toInt() and 0xff shl 8) or (d[3].toInt() and 0xff shl 16)
            if (bodyLen != d.size - 4) throw PatchException("NVM length ${d.size - 4} does not match its header $bodyLen")
            val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
            val out = mutableListOf<Entry>()
            var o = 4
            while (o < d.size) {
                if (o + 12 > d.size) throw PatchException("NVM entry header cut off at $o")
                val tag = b.getShort(o).toInt() and 0xffff
                val len = b.getShort(o + 2).toInt() and 0xffff
                if (o + 12 + len > d.size) throw PatchException("NVM tag $tag cut off at $o")
                out += Entry(tag, d.copyOfRange(o, o + 12 + len))
                o += 12 + len
            }
            return out
        }

        fun merge(stock: ByteArray, source: ByteArray): ByteArray {
            val src = entries(source)
            val have = src.map { it.tag }.toSet()
            val body = ByteArrayOutputStream()
            for (e in src) body.write(e.raw)
            for (e in entries(stock)) if (e.tag !in have) body.write(e.raw)
            val n = body.size()
            if (n >= 1 shl 24) throw PatchException("merged NVM too large")
            return byteArrayOf(source[0], n.toByte(), (n shr 8).toByte(), (n shr 16).toByte()) + body.toByteArray()
        }

        fun sha256(b: ByteArray): String = QhsProfile.sha256(b)
    }
}
