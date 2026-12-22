// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import dev.shizuka.galaxy.core.QleaPriority
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Profile and on-device patchers for aptX Adaptive LE (QLEA) from
 * profiles/<id>/qlea.json. Patches:
 * - libbluetooth_jni.so (shared with AptxFeature via SharedTargetSpec)
 * - btaudio_offload_if.so (audio HAL)
 * - audio_set_configurations.json & audio_set_scenarios.json (LE Audio Media configs)
 * - usecaseKvManager.xml (1-line fix removing BtFormat=APTX_AD_QLEA GKV on BLE TX
 *   so ACDB opens COPv2 Depacketizer 0x40a4 wired to QLEA encoder 0x44bf via IMCL)
 */
class QleaProfile(
    val jni: ElfTarget,
    val btao: ElfTarget,
    val configurations: JsonTarget,
    val scenarios: JsonTarget,
    val usecaseKv: XmlTarget,
    val dspConfigPath: String,
    val qhsHciOcf: Int,
    val qhsHciCommands: List<ByteArray>,
    /** Ganges does not use the Hamilton BTM_ConfigQHS / Tag 248 host requests until verified. */
    val qhsHciEnabled: Boolean = true,
) {
    class FileEdit(val offset: Int, val before: ByteArray, val after: ByteArray) {
        init {
            require(before.size == after.size && before.isNotEmpty()) { "edit at 0x${offset.toString(16)}: size mismatch" }
        }
    }

    data class ElfTarget(
        val path: String,
        val namespaces: List<String>,
        val stockSha256: String,
        val testedPatchedSha256: String?,
        val edits: List<FileEdit>,
    )

    data class JsonTarget(
        val path: String,
        val namespaces: List<String>,
        val stockSha256: String,
    )

    data class XmlTarget(
        val path: String,
        val namespaces: List<String>,
        val deviceId: String,
        val codecFormat: String,
        val removeKey: String,
        val removeValue: String,
    )

    /** Applies in-place byte edits for [target] onto [bytes], verifying stock bytes first. */
    fun patchElf(target: ElfTarget, bytes: ByteArray, checkStockSha: Boolean = true): ByteArray {
        if (checkStockSha) {
            val sha = AppendPatcher.sha256(bytes)
            require(sha == target.stockSha256) { "${target.path}: ${sha.take(16)}… is not the profiled build" }
        }
        val out = bytes.copyOf()
        val touched = HashSet<Int>()
        for (e in target.edits) {
            require(e.offset >= 0 && e.offset <= bytes.size && e.before.size <= bytes.size - e.offset) {
                "${target.path}: edit 0x${e.offset.toString(16)} out of bounds"
            }
            require(bytes.copyOfRange(e.offset, e.offset + e.before.size).contentEquals(e.before)) {
                "${target.path}: stock bytes at 0x${e.offset.toString(16)} differ from profile"
            }
            for (i in e.after.indices) {
                require(touched.add(e.offset + i)) { "${target.path}: overlapping edit at 0x${(e.offset + i).toString(16)}" }
                out[e.offset + i] = e.after[i]
            }
        }
        if (checkStockSha && target.testedPatchedSha256 != null) {
            val sha = AppendPatcher.sha256(out)
            require(sha == target.testedPatchedSha256) {
                "${target.path}: patched hash ${sha.take(16)}… != tested ${target.testedPatchedSha256.take(16)}…"
            }
        }
        return out
    }

    /** Inserts QLEA V2 48/96 kHz (HQ & Low-Latency) and LC3 7.5 ms low-latency codec, QoS, and audio-set entries into stock audio_set_configurations.json. */
    fun patchAudioSetConfigurations(stockJson: String): String = try {
        val root = JSONObject(stockJson)
        val codecs = root.getJSONArray("codec_configurations")
        val qos = root.getJSONArray("qos_configurations")
        val configs = root.getJSONArray("configurations")

        val codecEntries = listOf(
            qleaCodecConfig(CODEC_48, 8),
            qleaCodecConfig(CODEC_96, 10),
            lc3LowLatencyCodecConfig(CODEC_LC3_48_3_155, 155),
        )
        val qosEntries = listOf(
            QosSpec(QOS_R15_L110, retransmissionNumber = 15, maxTransportLatency = 110),
            QosSpec(QOS_R3_L8, retransmissionNumber = 3, maxTransportLatency = 8, targetLatency = "LOW"),
            QosSpec(QOS_R3_L15, retransmissionNumber = 3, maxTransportLatency = 15, targetLatency = "LOW"),
        ).map(QosSpec::toJson)
        val configEntries = listOf(
            SetConfigSpec(CFG_48, CODEC_48, QOS_R15_L110),
            SetConfigSpec(CFG_96, CODEC_96, QOS_R15_L110),
            SetConfigSpec(CFG_LC3_LL_155_R3_L8, CODEC_LC3_48_3_155, QOS_R3_L8),
            SetConfigSpec(CFG_LC3_LL_155_R3_L15, CODEC_LC3_48_3_155, QOS_R3_L15),
            SetConfigSpec(CFG_LC3_LL_155, CODEC_LC3_48_3_155, QOS_LOW_LATENCY),
        ).map(SetConfigSpec::toJson)

        root.put("codec_configurations", prependUniqueByName(codecs, codecEntries))
        root.put("qos_configurations", prependUniqueByName(qos, qosEntries))
        root.put("configurations", prependUniqueByName(configs, configEntries))
        root.toString(4) + "\n"
    } catch (e: JSONException) {
        throw PatchException("invalid audio_set_configurations.json: ${e.message}")
    }

    /** Updates the "Media" and "Game" scenarios in stock audio_set_scenarios.json according to [priority]. */
    fun patchAudioSetScenarios(stockJson: String, priority: QleaPriority): String = try {
        val root = JSONObject(stockJson)
        val scns = root.getJSONArray("scenarios")
        val managedMedia = setOf(
            CFG_48,
            CFG_96,
            CFG_LC3_LL_155_R3_L8,
            CFG_LC3_LL_155_R3_L15,
            CFG_LC3_LL_155,
        )
        val gameTop = listOf(
            CFG_LC3_LL_155_R3_L8,
            CFG_LC3_LL_155_R3_L15,
            CFG_LC3_LL_155,
            STOCK_LC3_48_3_LL,
            STOCK_LC3_48_1_LL,
        )
        var foundMedia = false
        for (i in 0 until scns.length()) {
            val s = scns.getJSONObject(i)
            when (s.optString("name")) {
                "Media" -> {
                    foundMedia = true
                    val existing = s.getJSONArray("configurations")
                    val kept = mutableListOf<String>()
                    for (j in 0 until existing.length()) {
                        val c = existing.getString(j)
                        if (c !in managedMedia) kept += c
                    }
                    val ordered = when (priority) {
                        QleaPriority.LOSSLESS_48 -> listOf(CFG_48, CFG_96) + kept
                        QleaPriority.HQ_96 -> listOf(CFG_96, CFG_48) + kept
                        QleaPriority.LC3_LL -> gameTop + kept.filterNot { it in gameTop }
                        QleaPriority.LC3 -> kept
                    }
                    s.put("configurations", JSONArray(ordered))
                }
                "Game" -> {
                    val existing = s.getJSONArray("configurations")
                    val kept = mutableListOf<String>()
                    for (j in 0 until existing.length()) {
                        val c = existing.getString(j)
                        if (c !in gameTop) kept += c
                    }
                    s.put("configurations", JSONArray(gameTop + kept))
                }
            }
        }
        if (!foundMedia) throw PatchException("audio_set_scenarios.json has no Media scenario")
        root.toString(4) + "\n"
    } catch (e: JSONException) {
        throw PatchException("invalid audio_set_scenarios.json: ${e.message}")
    }

    /**
     * Removes the single `<graph_kv key="0xB5000000" value="0xB5000007"/>` line inside
     * `<device id="PAL_DEVICE_IN_BLUETOOTH_BLE">` / `<keys_and_values CodecFormat="CODEC_TYPE_APTX_AD_QLEA" Hostless="TRUE">`
     * so ACDB selects subgraph 0xb000010c (COPv2 Depacketizer 0x40a4 wired to QLEA 0x44bf).
     */
    fun patchUsecaseKvManager(stockXml: String): String {
        val deviceHeader = Regex("""<device\s+id="${Regex.escape(usecaseKv.deviceId)}"\s*>""")
        val deviceStart = deviceHeader.find(stockXml)?.range?.first
            ?: throw PatchException("usecaseKvManager.xml missing device ${usecaseKv.deviceId}")
        val deviceEnd = stockXml.indexOf("</device>", deviceStart)
            .takeIf { it > deviceStart }
            ?: throw PatchException("usecaseKvManager.xml unclosed device ${usecaseKv.deviceId}")

        val deviceSlice = stockXml.substring(deviceStart, deviceEnd)
        val kvHeader = Regex("""<keys_and_values\b[^>]*CodecFormat="${Regex.escape(usecaseKv.codecFormat)}"[^>]*Hostless="TRUE"[^>]*>""")
        val kvMatch = kvHeader.find(deviceSlice)
            ?: throw PatchException("usecaseKvManager.xml missing ${usecaseKv.codecFormat} Hostless block")
        val kvStart = deviceStart + kvMatch.range.first
        val kvEnd = stockXml.indexOf("</keys_and_values>", kvStart)
            .takeIf { it in (kvStart + 1)..deviceEnd }
            ?: throw PatchException("usecaseKvManager.xml unclosed keys_and_values for ${usecaseKv.codecFormat}")

        val kvSlice = stockXml.substring(kvStart, kvEnd)
        val lineRegex = Regex(
            """^[ \t]*<graph_kv\b[^>]*\bkey\s*=\s*"${Regex.escape(usecaseKv.removeKey)}"[^>]*\bvalue\s*=\s*"${Regex.escape(usecaseKv.removeValue)}"[^>]*/>[ \t]*\r?\n""",
            RegexOption.MULTILINE,
        )
        val matches = lineRegex.findAll(kvSlice).toList()
        if (matches.isEmpty()) {
            // Only a block with no such graph_kv key is already in the desired state (Ganges stock).
            // If the key is present in an unexpected layout, fail instead of silently keeping it.
            val keyPresent = Regex(
                """<graph_kv\b[^>]*\bkey\s*=\s*"${Regex.escape(usecaseKv.removeKey)}"[^>]*>""",
            ).containsMatchIn(kvSlice)
            if (keyPresent) {
                throw PatchException(
                    "usecaseKvManager.xml has ${usecaseKv.removeKey} in an unexpected layout in ${usecaseKv.codecFormat}",
                )
            }
            return stockXml
        }
        if (matches.size > 1) {
            throw PatchException(
                "usecaseKvManager.xml expected at most 1 ${usecaseKv.removeKey}=${usecaseKv.removeValue} line in ${usecaseKv.codecFormat}, found ${matches.size}",
            )
        }
        val m = matches.single()
        val absStart = kvStart + m.range.first
        val absEnd = kvStart + m.range.last + 1
        return stockXml.substring(0, absStart) + stockXml.substring(absEnd)
    }

    companion object {
        const val CODEC_48 = "VND_Two-OneChan-SnkAse-Aptx_Le_V2_48"
        const val CODEC_96 = "VND_Two-OneChan-SnkAse-Aptx_Le_V2_96"
        const val CODEC_LC3_48_3_155 = "SHZ_Two-OneChan-SnkAse-Lc3_48_3_155octs"
        const val QOS_R15_L110 = "VND_QoS_Config_R15_L110"
        const val QOS_R3_L8 = "VND_QoS_Config_R3_L8"
        const val QOS_R3_L15 = "VND_QoS_Config_R3_L15"
        const val QOS_LOW_LATENCY = "QoS_Config_Low_Latency"
        const val CFG_48 = "VND_Two-OneChan-SnkAse-Aptx_Le_V2_48_High_Reliability"
        const val CFG_96 = "VND_Two-OneChan-SnkAse-Aptx_Le_V2_96_High_Reliability"
        const val CFG_LC3_LL_155_R3_L8 = "SHZ_Two-OneChan-SnkAse-Lc3_48_3_155octs_R3_L8"
        const val CFG_LC3_LL_155_R3_L15 = "SHZ_Two-OneChan-SnkAse-Lc3_48_3_155octs_R3_L15"
        const val CFG_LC3_LL_155 = "SHZ_Two-OneChan-SnkAse-Lc3_48_3_155octs_Low_Latency"
        const val STOCK_LC3_48_3_LL = "Two-OneChan-SnkAse-Lc3_48_3_Low_Latency"
        const val STOCK_LC3_48_1_LL = "Two-OneChan-SnkAse-Lc3_48_1_Low_Latency"

        fun parse(text: String): QleaProfile = try {
            val j = JSONObject(text)
            require(j.getInt("schema") == 1) { "unsupported qlea.json schema" }
            val jni = parseElfTarget(j.getJSONObject("jni"))
            val btao = parseElfTarget(j.getJSONObject("btao"))
            val configurations = parseJsonTarget(j.getJSONObject("audio_set_configurations"))
            val scenarios = parseJsonTarget(j.getJSONObject("audio_set_scenarios"))
            val usecaseKv = parseXmlTarget(j.getJSONObject("usecase_kv_manager"))
            val allPaths = listOf(jni.path, btao.path, configurations.path, scenarios.path, usecaseKv.path)
            require(allPaths.toSet().size == allPaths.size) { "duplicate target path in qlea.json" }
            val qhsHciOcf = parseHexInt(j.getString("qhs_hci_ocf"))
            require(qhsHciOcf in 0..0x3ff) { "invalid qhs_hci_ocf 0x${qhsHciOcf.toString(16)}" }
            val qhsHciEnabled = j.optBoolean("qhs_hci_enabled", true)
            val cmds = j.getJSONArray("qhs_hci_commands")
            val qhsHciCommands = List(cmds.length()) { decodeHex(cmds.getString(it)) }
            require(!qhsHciEnabled || (qhsHciCommands.isNotEmpty() && qhsHciCommands.all { it.isNotEmpty() })) {
                "qhs_hci_commands must be non-empty"
            }
            QleaProfile(
                jni = jni,
                btao = btao,
                configurations = configurations,
                scenarios = scenarios,
                usecaseKv = usecaseKv,
                dspConfigPath = j.getString("dsp_config_path"),
                qhsHciOcf = qhsHciOcf,
                qhsHciCommands = qhsHciCommands,
                qhsHciEnabled = qhsHciEnabled,
            )
        } catch (e: JSONException) {
            throw PatchException("invalid qlea.json: ${e.message}")
        } catch (e: NumberFormatException) {
            throw PatchException("invalid number in qlea.json: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw PatchException("invalid qlea.json: ${e.message}")
        }

        private fun parseNamespaces(j: JSONObject, path: String): List<String> {
            val ns = j.getJSONArray("namespaces")
            val list = List(ns.length()) { ns.getString(it) }
            require(list.isNotEmpty() && list.all { it == "init" || it == "zygote" }) {
                "$path: invalid namespaces $list"
            }
            require(list.size == list.toSet().size) { "$path: duplicate namespaces" }
            return list
        }

        private fun parseElfTarget(j: JSONObject): ElfTarget {
            val path = j.getString("path")
            val edits = j.getJSONArray("edits")
            return ElfTarget(
                path = path,
                namespaces = parseNamespaces(j, path),
                stockSha256 = j.getString("stock_sha256"),
                testedPatchedSha256 = j.optString("tested_patched_sha256").takeIf { it.isNotEmpty() && !j.isNull("tested_patched_sha256") },
                edits = List(edits.length()) { i ->
                    val e = edits.getJSONObject(i)
                    val off = parseHexInt(e.getString("offset"))
                    val after = decodeHex(e.getString("after"))
                    val before = if (e.has("before_zero_len")) {
                        val len = e.getInt("before_zero_len")
                        require(len >= 0) { "negative before_zero_len $len" }
                        ByteArray(len)
                    } else decodeHex(e.getString("before"))
                    FileEdit(off, before, after)
                },
            )
        }

        private fun parseJsonTarget(j: JSONObject): JsonTarget {
            val path = j.getString("path")
            return JsonTarget(path, parseNamespaces(j, path), j.getString("stock_sha256"))
        }

        private fun parseXmlTarget(j: JSONObject): XmlTarget {
            val path = j.getString("path")
            return XmlTarget(
                path = path,
                namespaces = parseNamespaces(j, path),
                deviceId = j.getString("device_id"),
                codecFormat = j.getString("codec_format"),
                removeKey = j.getString("remove_key"),
                removeValue = j.getString("remove_value"),
            )
        }

        private fun qleaCodecConfig(name: String, samplingFreqEnum: Int): JSONObject = JSONObject()
            .put("name", name)
            .put("subconfigurations", JSONArray().put(
                JSONObject()
                    .put("ase_cnt", 2)
                    .put("direction", "SINK")
                    .put("codec_id", JSONObject()
                        .put("coding_format", 255)
                        .put("vendor_company_id", 10)
                        .put("vendor_codec_id", 1))
                    .put("codec_configuration", JSONArray().put(
                        JSONObject()
                            .put("name", "sampling_frequency")
                            .put("type", 129)
                            .put("compound_value", JSONObject().put("value", JSONArray().put(samplingFreqEnum))),
                    ))
                    .put("ase_channel_cnt", 1),
            ))

        private fun lc3LowLatencyCodecConfig(name: String, octetsPerFrame: Int): JSONObject = JSONObject()
            .put("name", name)
            .put("subconfigurations", JSONArray().put(
                JSONObject()
                    .put("ase_cnt", 2)
                    .put("direction", "SINK")
                    .put("codec_id", JSONObject()
                        .put("coding_format", 6)
                        .put("vendor_company_id", 0)
                        .put("vendor_codec_id", 0))
                    .put("codec_configuration", JSONArray()
                        .put(JSONObject()
                            .put("name", "sampling_frequency")
                            .put("type", 1)
                            .put("compound_value", JSONObject().put("value", JSONArray().put(8))))
                        .put(JSONObject()
                            .put("name", "frame_duration")
                            .put("type", 2)
                            .put("compound_value", JSONObject().put("value", JSONArray().put(0))))
                        .put(JSONObject()
                            .put("name", "octets_per_codec_frame")
                            .put("type", 4)
                            .put("compound_value", JSONObject().put("value", JSONArray().put(octetsPerFrame and 0xff).put((octetsPerFrame shr 8) and 0xff))))
                        .put(JSONObject()
                            .put("name", "codec_frame_blocks_per_sdu")
                            .put("type", 5)
                            .put("compound_value", JSONObject().put("value", JSONArray().put(1)))))
                    .put("ase_channel_cnt", 1),
            ))

        private data class QosSpec(
            val name: String,
            val retransmissionNumber: Int,
            val maxTransportLatency: Int,
            val targetLatency: String? = null,
        ) {
            fun toJson(): JSONObject = JSONObject().apply {
                put("name", name)
                if (targetLatency != null) put("target_latency", targetLatency)
                put("retransmission_number", retransmissionNumber)
                put("max_transport_latency", maxTransportLatency)
            }
        }

        private data class SetConfigSpec(
            val name: String,
            val codecName: String,
            val qosName: String,
        ) {
            fun toJson(): JSONObject = JSONObject()
                .put("name", name)
                .put("codec_config_name", codecName)
                .put("qos_config_name", JSONArray().put(qosName))
        }

        private fun prependUniqueByName(existing: JSONArray, entries: List<JSONObject>): JSONArray {
            val names = entries.map { it.getString("name") }.toSet()
            val out = JSONArray()
            entries.forEach { out.put(it) }
            for (i in 0 until existing.length()) {
                val item = existing.getJSONObject(i)
                if (item.optString("name") !in names) out.put(item)
            }
            return out
        }

        private fun parseHexInt(s: String): Int =
            if (s.startsWith("0x", ignoreCase = true)) s.substring(2).toInt(16) else s.toInt()

        internal fun decodeHex(hex: String): ByteArray {
            if (hex.length % 2 != 0) throw PatchException("odd hex length: ${hex.length}")
            fun nibble(c: Char): Int = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> throw PatchException("invalid hex character '$c'")
            }
            return ByteArray(hex.length / 2) { i ->
                ((nibble(hex[i * 2]) shl 4) or nibble(hex[i * 2 + 1])).toByte()
            }
        }
    }
}
