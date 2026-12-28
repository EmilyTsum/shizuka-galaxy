// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import org.json.JSONObject

/** Reads profiles/<device>/gsl-quality-lock.json. */
object GslProfiles {
    fun parse(json: String, stockSha256: String): GslProfile {
        val root = JSONObject(json)
        require(root.getInt("schema") == 1) { "unsupported profile schema" }
        val builds = root.getJSONArray("builds")
        for (i in 0 until builds.length()) {
            val b = builds.getJSONObject(i)
            if (b.getString("sha256") == stockSha256) {
                val regStr = b.getString("graph_register")
                val reg = regStr.removePrefix("x").toIntOrNull()
                require(regStr.startsWith("x") && reg != null && reg in 19..28) { "unsupported graph register $regStr" }
                return GslProfile(
                    stockSha256 = stockSha256,
                    spfFillReturnRva = hex(b.getString("spf_fill_return_rva")),
                    encoderSg = hex(root.getString("encoder_sg")),
                    graphPortOffset = hex(b.getString("graph_port_offset")),
                    graphRegister = reg!!,
                    triggerOpen = root.optBoolean("trigger_open", false),
                    notifyOpen = root.optBoolean("notify_open", false),
                )
            }
        }
        throw PatchException("no profile entry for libar-gsl.so $stockSha256")
    }

    private fun hex(s: String): Long = java.lang.Long.decode(s)
}
