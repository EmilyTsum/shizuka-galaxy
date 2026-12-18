// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import dev.shizuka.galaxy.core.FeatureMount
import dev.shizuka.galaxy.core.FeatureRecord
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.QleaSettings
import dev.shizuka.galaxy.core.QualityLockSettings
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

class QleaProfileTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val profileFile = File(root, "profiles/samsung-sm-s931z-dzif/qlea.json")

    @Test
    fun parsesDeviceProfile() {
        val p = QleaProfile.parse(profileFile.readText())
        assertEquals("/apex/com.android.bt/lib64/libbluetooth_jni.so", p.jni.path)
        assertEquals("/vendor/lib64/btaudio_offload_if.so", p.btao.path)
        assertEquals(17, p.jni.edits.size)
        assertEquals(5, p.btao.edits.size)
        assertEquals(0x51, p.qhsHciOcf)
        assertEquals(3, p.qhsHciCommands.size)
    }

    @Test
    fun patchesUsecaseKvManagerSingleLine() {
        val p = QleaProfile.parse(profileFile.readText())
        val xml = """
            <device id="PAL_DEVICE_IN_BLUETOOTH_BLE">
                <keys_and_values CodecFormat="CODEC_TYPE_LC3" Hostless="TRUE">
                    <graph_kv key="0xB5000000" value="0xB5000005"/>
                </keys_and_values>
                <keys_and_values CodecFormat="CODEC_TYPE_APTX_AD_QLEA" Hostless="TRUE">
                    <!-- DEVICETX - BT_TX -->
                    <graph_kv key="0xA3000000" value="0xA3000002"/>
                    <!-- BT_PROFILE - BLE -->
                    <graph_kv key="0xB4000000" value="0xB4000003"/>
                    <!-- BT_FORMAT - APTX_AD_QLEA -->
                    <graph_kv key="0xB5000000" value="0xB5000007"/>
                </keys_and_values>
                <keys_and_values CodecFormat="CODEC_TYPE_APTX_AD_R4" Hostless="TRUE">
                    <graph_kv key="0xA3000000" value="0xA3000002"/>
                </keys_and_values>
            </device>
        """.trimIndent() + "\n"
        val patched = p.patchUsecaseKvManager(xml)
        assertFalse(patched.contains("0xB5000007"))
        assertTrue(patched.contains("0xB5000005"))
        assertTrue(patched.contains("0xB4000003"))
        try {
            p.patchUsecaseKvManager(patched)
            fail("expected failure when line already removed")
        } catch (_: PatchException) {
            // expected
        }
    }

    @Test
    fun patchesAudioSetConfigurationsAndScenarios() {
        val p = QleaProfile.parse(profileFile.readText())
        val cfgStock = JSONObject()
            .put("codec_configurations", JSONArray().put(JSONObject().put("name", "LC3_48")))
            .put("qos_configurations", JSONArray().put(JSONObject().put("name", "QoS_LC3")))
            .put("configurations", JSONArray().put(JSONObject().put("name", "Set_LC3")))
            .toString()
        val cfgPatched = JSONObject(p.patchAudioSetConfigurations(cfgStock))
        assertEquals(QleaProfile.CODEC_48, cfgPatched.getJSONArray("codec_configurations").getJSONObject(0).getString("name"))
        assertEquals(QleaProfile.CODEC_96, cfgPatched.getJSONArray("codec_configurations").getJSONObject(1).getString("name"))
        assertEquals(QleaProfile.CODEC_LC3_48_3_155, cfgPatched.getJSONArray("codec_configurations").getJSONObject(2).getString("name"))
        val qleaQos = cfgPatched.getJSONArray("qos_configurations").getJSONObject(0)
        assertEquals(QleaProfile.QOS_R15_L110, qleaQos.getString("name"))
        assertEquals("VND_QoS_Config_R15_L110", qleaQos.getString("name"))
        assertEquals(15, qleaQos.getInt("retransmission_number"))
        assertEquals(110, qleaQos.getInt("max_transport_latency"))
        val qleaLlQos = cfgPatched.getJSONArray("qos_configurations").getJSONObject(1)
        assertEquals(QleaProfile.QOS_R3_L30, qleaLlQos.getString("name"))
        assertEquals("LOW", qleaLlQos.getString("target_latency"))
        assertEquals(3, qleaLlQos.getInt("retransmission_number"))
        assertEquals(30, qleaLlQos.getInt("max_transport_latency"))
        assertEquals(QleaProfile.QOS_R3_L8, cfgPatched.getJSONArray("qos_configurations").getJSONObject(2).getString("name"))
        assertEquals(QleaProfile.QOS_R3_L15, cfgPatched.getJSONArray("qos_configurations").getJSONObject(3).getString("name"))
        val cfg48 = cfgPatched.getJSONArray("configurations").getJSONObject(0)
        val cfg96 = cfgPatched.getJSONArray("configurations").getJSONObject(1)
        val cfg48Ll = cfgPatched.getJSONArray("configurations").getJSONObject(2)
        assertEquals(QleaProfile.CFG_48, cfg48.getString("name"))
        assertEquals(QleaProfile.QOS_R15_L110, cfg48.getJSONArray("qos_config_name").getString(0))
        assertEquals(QleaProfile.CFG_96, cfg96.getString("name"))
        assertEquals(QleaProfile.QOS_R15_L110, cfg96.getJSONArray("qos_config_name").getString(0))
        assertEquals(QleaProfile.CFG_48_LL, cfg48Ll.getString("name"))
        assertEquals(QleaProfile.CODEC_48, cfg48Ll.getString("codec_config_name"))
        assertEquals(QleaProfile.QOS_R3_L30, cfg48Ll.getJSONArray("qos_config_name").getString(0))
        assertEquals(QleaProfile.CFG_LC3_LL_155_R3_L8, cfgPatched.getJSONArray("configurations").getJSONObject(3).getString("name"))
        assertEquals(QleaProfile.CFG_LC3_LL_155_R3_L15, cfgPatched.getJSONArray("configurations").getJSONObject(4).getString("name"))
        assertEquals(QleaProfile.CFG_LC3_LL_155, cfgPatched.getJSONArray("configurations").getJSONObject(5).getString("name"))

        val scnStock = JSONObject().put("scenarios", JSONArray()
            .put(JSONObject().put("name", "Media").put("configurations", JSONArray().put("LC3_Media_1")))
            .put(JSONObject().put("name", "Game").put("configurations", JSONArray()
                .put("Two-OneChan-SnkAse-Lc3_48_2_Low_Latency")
                .put(QleaProfile.STOCK_LC3_48_3_LL)))
        ).toString()

        fun scnList(name: String, pri: QleaPriority): List<String> {
            val scns = JSONObject(p.patchAudioSetScenarios(scnStock, pri)).getJSONArray("scenarios")
            val s = (0 until scns.length()).map { scns.getJSONObject(it) }.first { it.getString("name") == name }
            val a = s.getJSONArray("configurations")
            return List(a.length()) { a.getString(it) }
        }
        assertEquals(listOf(QleaProfile.CFG_48, QleaProfile.CFG_96, "LC3_Media_1"), scnList("Media", QleaPriority.LOSSLESS_48))
        assertEquals(listOf(QleaProfile.CFG_96, QleaProfile.CFG_48, "LC3_Media_1"), scnList("Media", QleaPriority.HQ_96))
        assertEquals(
            listOf(QleaProfile.CFG_48_LL, QleaProfile.CFG_48, QleaProfile.CFG_96, "LC3_Media_1"),
            scnList("Media", QleaPriority.APTX_LL),
        )
        assertEquals(
            listOf(
                QleaProfile.CFG_LC3_LL_155_R3_L8,
                QleaProfile.CFG_LC3_LL_155_R3_L15,
                QleaProfile.CFG_LC3_LL_155,
                QleaProfile.STOCK_LC3_48_3_LL,
                QleaProfile.STOCK_LC3_48_1_LL,
                "LC3_Media_1",
            ),
            scnList("Media", QleaPriority.LC3_LL),
        )
        assertEquals(listOf("LC3_Media_1"), scnList("Media", QleaPriority.LC3))
        assertEquals(
            listOf(
                QleaProfile.CFG_LC3_LL_155_R3_L8,
                QleaProfile.CFG_LC3_LL_155_R3_L15,
                QleaProfile.CFG_LC3_LL_155,
                QleaProfile.STOCK_LC3_48_3_LL,
                QleaProfile.STOCK_LC3_48_1_LL,
                "Two-OneChan-SnkAse-Lc3_48_2_Low_Latency",
            ),
            scnList("Game", QleaPriority.LC3_LL),
        )
        assertTrue(QleaPriority.LOSSLESS_48.isAptx)
        assertTrue(QleaPriority.HQ_96.isAptx)
        assertTrue(QleaPriority.APTX_LL.isAptx)
        assertTrue(QleaPriority.APTX_LL.isLowLatency)
        assertTrue(QleaPriority.APTX_LL.needsDspConfig)
        assertFalse(QleaPriority.LC3_LL.isAptx)
        assertTrue(QleaPriority.LC3_LL.isLowLatency)
        assertFalse(QleaPriority.LC3.isAptx)
        assertEquals(QleaPriority.APTX_LL, QleaPriority.parse("aptx_ll"))
        assertEquals(QleaPriority.LC3_LL, QleaPriority.parse("lc3_ll"))
    }

    @Test
    fun settingsAndOwnDigestRoundTrip() {
        val s = QualityLockSettings(emptyMap(), statusNotification = true,
            qlea = QleaSettings(QleaPriority.HQ_96, QleaQuality.AUTO6))
        val parsed = QualityLockSettings.parse(s.toJson().toString())
        assertEquals(QleaPriority.HQ_96, parsed.qlea.priority)
        assertEquals(QleaQuality.AUTO6, parsed.qlea.quality)
        assertTrue(QleaQuality.AUTO5.configText().contains("max_qhs=5"))
        assertFalse(QleaQuality.AUTO5.configText().contains("force_qhs"))
        assertFalse(QleaQuality.AUTO6.configText().contains("force_qhs"))
        assertFalse(QleaQuality.AUTO6.configText().contains("min_qhs"))
        // A lock pins the range at one level.
        val lock = QleaQuality.LOCK4.configText()
        assertTrue(lock.contains("min_qhs=4") && lock.contains("max_qhs=4") && lock.contains("force_qhs=4"))
        // Settings written before the rename keep their meaning.
        assertEquals(QleaQuality.AUTO6, QleaSettings.parse(org.json.JSONObject().put("qhs", "qhs6_adaptive")).quality)
        assertEquals(QleaQuality.LOCK3, QleaQuality.parse("qhs3"))
        assertEquals(QleaQuality.DEFAULT, QleaSettings.parse(org.json.JSONObject()).quality)

        val m1 = FeatureMount("/a", "s", "/p1", "composed_sha_1", "lbl", listOf("zygote"), ownSha256 = "own_sha")
        val m2 = FeatureMount("/a", "s", "/p2", "composed_sha_2", "lbl", listOf("zygote"), ownSha256 = "own_sha")
        assertEquals(FeatureRecord.digestOf(listOf(m1)), FeatureRecord.digestOf(listOf(m2)))
        assertEquals("own_sha", FeatureMount.parse(m1.toJson()).ownSha256)
    }

    @Test
    fun reproducesRealElfsAndComposesWithAptx() {
        val dir = System.getenv("SHIZUKA_QLEA_STOCK_DIR")?.let(::File)
        assumeTrue("SHIZUKA_QLEA_STOCK_DIR not set", dir?.isDirectory == true)
        val p = QleaProfile.parse(profileFile.readText())
        val stockJni = File(dir!!, "s25_libbluetooth_jni.so").readBytes()
        val stockBtao = File(dir, "s25_btaudio_offload_if.so").readBytes()

        val qleaJni = p.patchElf(p.jni, stockJni, checkStockSha = true)
        assertEquals(p.jni.testedPatchedSha256, AppendPatcher.sha256(qleaJni))
        val qleaBtao = p.patchElf(p.btao, stockBtao, checkStockSha = true)
        assertEquals(p.btao.testedPatchedSha256, AppendPatcher.sha256(qleaBtao))
        // Dynamic BtaoQleaPatcher must locate all 3 hook sites and produce the exact same bytes on stock btaudio_offload_if.so.
        val dynSites = BtaoQleaPatcher.analyze(stockBtao)
        assertEquals(listOf(0x14cccL to 8, 0x14f10L to 8), dynSites.fmtSites)
        assertEquals(0x15024L, dynSites.cfgBranchSite)
        assertEquals(0x137d0L, dynSites.cfgReturnTarget)
        assertEquals(20, dynSites.cfgBaseReg)
        assertEquals(0x90, dynSites.frameDurSpOffset)
        val dynBtao = BtaoQleaPatcher.patch(stockBtao)
        val diffs = qleaBtao.indices.filter { qleaBtao[it] != dynBtao[it] }
        assertEquals(
            "first diffs: ${diffs.take(8).map { "0x${it.toString(16)}: want=%02x got=%02x".format(qleaBtao[it], dynBtao[it]) }}",
            p.btao.testedPatchedSha256,
            AppendPatcher.sha256(dynBtao),
        )

        // Compose QLEA (layer 10) + AptxFeature (layer 20) on libbluetooth_jni.so!
        val nativeDir = File(root, "build/native")
        val aptxJson = File(nativeDir, "aptx.json")
        assumeTrue("run tools/build-aptx.sh first", aptxJson.isFile)
        val aptx = AptxProfile.parse(aptxJson.readText())
        val jniTarget = aptx.targets.first { it.key == "jni" }
        val payload = File(nativeDir, jniTarget.payload).readBytes()
        val composed = AppendPatcher.patch(qleaJni, payload, jniTarget, aptx.metadataVa, checkStockSha = false)

        // Verify moved program header table preserved QLEA's extended phdr[2] (filesz=memsz=0xb1e000)!
        val elf = Elf64(composed.bytes)
        val rxLoad = elf.phdrs.first { it.type == Elf64.PT_LOAD && it.vaddr == 0x348000L }
        assertEquals(0xb1e000L, rxLoad.filesz)
        assertEquals(0xb1e000L, rxLoad.memsz)
        // Verify QLEA cave bytes are intact at 0xe65200
        assertEquals(qleaJni.copyOfRange(0xe65200, 0xe65520).toList(), composed.bytes.copyOfRange(0xe65200, 0xe65520).toList())
    }

    @Test
    fun rejectsInvalidHexAndMalformedProfilesWithPatchException() {
        fun assertPatchEx(label: String, block: () -> Unit) {
            try {
                block()
                org.junit.Assert.fail("$label should throw PatchException")
            } catch (_: PatchException) {
                // expected
            }
        }

        // Valid hex still decodes cleanly.
        org.junit.Assert.assertArrayEquals(byteArrayOf(0x0a, 0xff.toByte()), QleaProfile.decodeHex("0aFF"))

        // Signed, non-hex, and odd-length hex must throw PatchException (not IllegalArgumentException / silent negative byte).
        assertPatchEx("signed hex -1") { QleaProfile.decodeHex("-1") }
        assertPatchEx("non-hex zz") { QleaProfile.decodeHex("zz") }
        assertPatchEx("odd hex abc") { QleaProfile.decodeHex("abc") }

        // Malformed / unsupported schema JSON must throw PatchException.
        assertPatchEx("empty json") { QleaProfile.parse("{}") }
        assertPatchEx("unsupported schema") { QleaProfile.parse("""{"schema": 99}""") }

        val p = QleaProfile.parse(profileFile.readText())
        assertPatchEx("missing Media scenario") {
            p.patchAudioSetScenarios("""{"scenarios": []}""", QleaPriority.LOSSLESS_48)
        }
        assertPatchEx("missing graph_kv line") {
            p.patchUsecaseKvManager(
                """<device id="PAL_DEVICE_IN_BLUETOOTH_BLE"><keys_and_values CodecFormat="CODEC_TYPE_APTX_AD_QLEA" Hostless="TRUE"></keys_and_values></device>""",
            )
        }
    }
}
