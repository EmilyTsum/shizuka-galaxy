// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.security.MessageDigest
import java.util.Locale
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
    /** Ganges does not report QHS in its vendor feature bytes; skip the feature-bit readback there. */
    val controllerReadback: Boolean = true,
    /** Discover every board NVM/firmware for the device's SoC instead of using [target]. */
    val discover: Boolean = false,
) {
    data class Edit(val offset: Int, val before: Byte, val after: Byte)

    /**
     * Patches the stock NVM to enable QHS. Uses the profiled byte offsets &
     * expected SHA-256 when [stock] matches the profiled file, and falls back
     * to tag-based Qualcomm TLV patching (Tags 161 & 162) on other board
     * revisions or firmware builds.
     */
    fun patch(stock: ByteArray): ByteArray {
        if (sha256(stock) == stockSha256) {
            val out = stock.copyOf()
            for (e in edits) {
                if (e.offset !in out.indices || out[e.offset] != e.before) {
                    throw PatchException("unexpected byte at ${e.offset}")
                }
                out[e.offset] = e.after
            }
            if (sha256(out) != patchedSha256) {
                throw PatchException("patched NVM does not match the profile")
            }
            return out
        }
        return QualcommNvm.enableQhs(stock)
    }

    /** Controller feature bits from a vendor command-complete payload (Hamilton/Hastings layout). */
    data class Features(val status: Int, val hex: String?, val qhsOn: Boolean? = null) {
        val valid get() = hex != null
    }

    fun features(reply: ByteArray): Features {
        val status = reply.firstOrNull()?.toInt()?.and(0xff) ?: return Features(-1, null)
        val valid = status == 0 && reply.size == 10 &&
            (reply[1].toInt() == 25 || reply[1].toInt() == 19) &&
            reply[2].toInt() == 0 && reply[3].toInt() == 1 && reply[4].toInt() == 0
        if (!valid) return Features(status, null)
        // Byte 8 (reply[5 + 3]) bits 0x30 are the QHS feature bits on both layouts.
        val qhs = (reply[8].toInt() and 0x30) == 0x30
        return Features(status, hex(reply.copyOfRange(5, 10)), qhs)
    }

    companion object {
        fun parse(text: String): QhsProfile {
            try {
                val j = JSONObject(text)
                if (j.getInt("schema") != 1) throw PatchException("unsupported qhs profile schema")
                val e = j.getJSONArray("edits")
                val fw = j.getJSONObject("firmware")
                val soc = j.getJSONObject("soc")
                val readback = j.optBoolean("controller_readback", true)
                val cf = j.optJSONObject("controller_features")
                if (readback && cf == null) throw PatchException("qhs profile is missing controller_features")
                return QhsProfile(
                    target = j.getString("target"),
                    stockSha256 = j.getString("stock_sha256"),
                    patchedSha256 = j.getString("patched_sha256"),
                    edits = (0 until e.length()).map { i ->
                        val o = e.getJSONObject(i)
                        Edit(
                            o.getInt("offset"),
                            parseHexByte(o.getString("before"), "edits[$i].before"),
                            parseHexByte(o.getString("after"), "edits[$i].after"),
                        )
                    },
                    firmwarePath = fw.getString("path"),
                    firmwareSha256 = fw.getString("sha256"),
                    socProperty = soc.getString("property"),
                    socValue = soc.getString("value"),
                    halService = j.getString("hal_service"),
                    ocf = cf?.getInt("ocf") ?: 29,
                    enabledHex = cf?.getString("enabled_hex").orEmpty(),
                    disabledHex = cf?.getString("disabled_hex").orEmpty(),
                    controllerReadback = readback,
                    discover = j.optBoolean("discover", false),
                )
            } catch (e: PatchException) {
                throw e
            } catch (e: Exception) {
                throw PatchException("invalid qhs profile: ${e.message}")
            }
        }

        private fun parseHexByte(raw: String, field: String): Byte {
            val clean = raw.trim().removePrefix("0x").removePrefix("0X")
            val v = clean.toIntOrNull(16)
            if (v == null || v !in 0..0xff) {
                throw PatchException("invalid hex byte for $field: '$raw'")
            }
            return v.toByte()
        }

        fun sha256(b: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(b))
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }
}
