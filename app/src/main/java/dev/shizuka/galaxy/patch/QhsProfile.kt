// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.security.MessageDigest
import org.json.JSONObject

/**
 * profiles/<id>/qhs.json: the Bluetooth controller NVM bytes that turn on
 * QHS, and how to read the controller's feature bits back.
 */
data class QhsProfile(
    val target: String,
    val stockSha256: String,
    val patchedSha256: String,
    val edits: List<Edit>,
    val firmwarePath: String,
    val firmwareSha256: String,
    val socProperty: String,
    val socValue: String,
    val halService: String,
    val ocf: Int,
    val enabledHex: String,
    val disabledHex: String,
) {
    data class Edit(val offset: Int, val before: Byte, val after: Byte)

    /** Applies the edits to the stock NVM. Throws if the input or the result is not the profiled file. */
    fun patch(stock: ByteArray): ByteArray {
        require(sha256(stock) == stockSha256) { "$target is not the profiled NVM" }
        val out = stock.copyOf()
        for (e in edits) {
            require(e.offset in out.indices && out[e.offset] == e.before) { "unexpected byte at ${e.offset}" }
            out[e.offset] = e.after
        }
        check(sha256(out) == patchedSha256) { "patched NVM does not match the profile" }
        return out
    }

    /** Controller feature bits from a vendor command-complete payload (Hamilton layout). */
    data class Features(val status: Int, val hex: String?) {
        val valid get() = hex != null
    }

    fun features(reply: ByteArray): Features {
        val status = reply.firstOrNull()?.toInt()?.and(0xff) ?: return Features(-1, null)
        val valid = status == 0 && reply.size == 10 && reply[1].toInt() == 25 && reply[2].toInt() == 0 &&
            reply[3].toInt() == 1 && reply[4].toInt() == 0
        return Features(status, if (valid) hex(reply.copyOfRange(5, 10)) else null)
    }

    companion object {
        fun parse(text: String): QhsProfile {
            val j = JSONObject(text)
            require(j.getInt("schema") == 1) { "unsupported qhs profile schema" }
            val e = j.getJSONArray("edits")
            val fw = j.getJSONObject("firmware")
            val soc = j.getJSONObject("soc")
            val cf = j.getJSONObject("controller_features")
            return QhsProfile(
                target = j.getString("target"),
                stockSha256 = j.getString("stock_sha256"),
                patchedSha256 = j.getString("patched_sha256"),
                edits = (0 until e.length()).map { i ->
                    val o = e.getJSONObject(i)
                    Edit(o.getInt("offset"), o.getString("before").toInt(16).toByte(), o.getString("after").toInt(16).toByte())
                },
                firmwarePath = fw.getString("path"),
                firmwareSha256 = fw.getString("sha256"),
                socProperty = soc.getString("property"),
                socValue = soc.getString("value"),
                halService = j.getString("hal_service"),
                ocf = cf.getInt("ocf"),
                enabledHex = cf.getString("enabled_hex"),
                disabledHex = cf.getString("disabled_hex"),
            )
        }

        fun sha256(b: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(b))
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
