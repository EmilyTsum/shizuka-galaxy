// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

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
    init {
        require(qhsByte in 0..4) { "qhs_byte $qhsByte out of range 0..4" }
        require(qhsMask in 1..0xff) { "qhs_mask 0x${qhsMask.toString(16)} out of range 1..0xff" }
    }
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

    /**
     * The NVM to mount: [source] fitted with [stock]'s board-specific tags.
     * [reference] is the device's own NVM for the board [source] was made for
     * ([nvm] target, e.g. `hmtnv20.b39`); tags where [stock] differs from it stay
     * [stock]'s (see [QualcommNvm.mergeBoard]). Verifies [source] against the profiled
     * releases and, when [stock] is the profiled stock NVM, the merged result too.
     */
    fun mergeNvm(stock: ByteArray, source: ByteArray, reference: ByteArray = stock): ByteArray {
        val srcSha = sha256(source)
        val matched = sources.firstOrNull { it.nvmSha256 == srcSha }
            ?: throw PatchException("${nvm.source} is not a profiled NVM")
        val out = QualcommNvm.mergeBoard(stock, reference, source)
        if (sha256(stock) == nvm.stockSha256 && sha256(out) != matched.mergedNvmSha256) {
            throw PatchException("merged NVM does not match the profile")
        }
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

        fun merge(stock: ByteArray, source: ByteArray): ByteArray = QualcommNvm.merge(stock, source)

        fun sha256(b: ByteArray): String = QhsProfile.sha256(b)
    }
}
