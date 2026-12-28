// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreStabilityTest {

    private fun withLocale(locale: Locale, block: () -> Unit) {
        val prev = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            block()
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun turkishAndGermanLocaleRoundTrips() {
        val profile = DeviceProfile("test", "vendor.audio-hal-aidl", 7, 12, 4096L, mapOf(48000 to 1))
        for (locale in listOf(Locale("tr", "TR"), Locale.GERMANY)) {
            withLocale(locale) {
                // Phase.TRIAL contains 'I' which breaks in Turkish without Locale.ROOT.
                val rec = FeatureRecord(phase = Phase.TRIAL, note = "trial active")
                val recJson = rec.toJson()
                assertEquals("trial", recJson.getString("phase"))
                assertEquals(Phase.TRIAL, FeatureRecord.parse(recJson).phase)

                // CodecSwitch state "PENDING" / "FAILED" contains 'I'.
                val sw = CodecSwitch(profile)
                sw.requested(CodecSwitch.Target("adaptive", "hq", 96000, 24), 0, 0)
                assertEquals("pending", sw.toJson(100)!!.getString("state"))
                sw.observe(null, 200)
                assertEquals("failed", sw.toJson(200)!!.getString("state"))

                // QleaSettings and QualityLockSettings.
                assertEquals(QleaPriority.LOSSLESS_48, QleaPriority.parse("48K"))
                assertEquals(QleaQuality.AUTO5, QleaQuality.parse("AUTO5"))
                assertEquals(LockMode.HQ96, LockMode.parse("HQ96"))
                assertEquals("AA:BB:CC:DD:EE:FF", QualityLockSettings.normalize("aa:bb:cc:dd:ee:ff"))
            }
        }
    }

    @Test
    fun optStringOrNullHandlesJsonNullAndEmpty() {
        val j = JSONObject()
            .put("present", "hello")
            .put("empty", "")
            .put("explicit_null", JSONObject.NULL)
        assertEquals("hello", j.optStringOrNull("present"))
        assertNull(j.optStringOrNull("empty"))
        assertNull(j.optStringOrNull("explicit_null"))
        assertNull(j.optStringOrNull("missing"))
    }

    @Test
    fun qleaSettingsAuto5OmitsForceQhsWhileLocksKeepIt() {
        val auto5Cfg = QleaQuality.AUTO5.configText()
        assertTrue(auto5Cfg.contains("global_settings.dynamic_ft=0"))
        assertTrue(auto5Cfg.contains("global_settings.min_qhs=4"))
        assertTrue(auto5Cfg.contains("global_settings.max_qhs=5"))
        assertFalse(auto5Cfg.contains("force_qhs"))
        assertNull(QleaQuality.AUTO5.startQhs)

        val auto6Cfg = QleaQuality.AUTO6.configText()
        assertTrue(auto6Cfg.contains("global_settings.dynamic_ft=0"))
        assertTrue(auto6Cfg.contains("global_settings.max_qhs=6"))
        assertFalse(auto6Cfg.contains("force_qhs"))

        for (locked in listOf(QleaQuality.LOCK6, QleaQuality.LOCK5, QleaQuality.LOCK4, QleaQuality.LOCK3)) {
            val cfg = locked.configText()
            assertTrue(cfg.contains("global_settings.dynamic_ft=0"))
            assertTrue(cfg.contains("global_settings.min_qhs=${locked.minQhs}"))
            assertTrue(cfg.contains("global_settings.max_qhs=${locked.maxQhs}"))
            assertTrue(cfg.contains("global_settings.force_qhs=${locked.startQhs}"))
        }

        val parsed = QleaSettings.parse(JSONObject().put("priority", JSONObject.NULL).put("quality", JSONObject.NULL))
        assertEquals(QleaPriority.LOSSLESS_48, parsed.priority)
        assertEquals(QleaQuality.AUTO5, parsed.quality)
    }

    @Test
    fun linkStatsResetsAllStateOnContextChangeAndGuardsNaNAndOverflow() {
        val stats = LinkStats()
        stats.feed(10.0, "aaaa:02: ADSP: dispatching Left Enc pkt #1 actual_data_len = 600")
        stats.feed(10.5, "aaaa:02: ADSP: dispatching Right Enc pkt #2 actual_data_len = 600")
        stats.feed(10.5, "aaaa:02: ADSP: set to desired value 420000")
        stats.feed(10.5, "aaaa:02: ADSP: Packet- #1 HQ State- STATE_ENCLEVEL_5_LOSSLESS Size- 1000 Channels- 2 Interval- 10.0")
        stats.feed(10.5, "aaaa:02: ADSP: the raw RSSI is -45")
        assertTrue(stats.active(10.5))
        assertEquals(-45, stats.rssiDbm)
        assertEquals("encoder", stats.levelSource)

        // Switching encoder context resets all per-context timestamps and values.
        stats.feed(11.0, "bbbb:02: ADSP: unrelated line")
        assertFalse(stats.active(11.0))
        assertNull(stats.targetBps)
        assertNull(stats.level)
        assertNull(stats.levelSource)
        assertNull(stats.rssiDbm)
        assertNull(stats.bitrateBps(11.0))

        // Non-finite timestamps are ignored.
        stats.feed(Double.NaN, "bbbb:02: ADSP: set to desired value 300000")
        stats.feed(Double.POSITIVE_INFINITY, "bbbb:02: ADSP: set to desired value 300000")
        assertFalse(stats.feed("NaN bbbb:02: ADSP: set to desired value 300000"))
        assertNull(stats.targetBps)

        // Huge Size- does not overflow Long into a negative frameBps.
        stats.feed(12.0, "bbbb:02: ADSP: Packet- #2 Size- 999999999999999999 Channels- 2 Interval- 10.0")
        assertNull(stats.bitrateBps(12.0))

        // Out-of-order / future timestamps are not considered fresh.
        stats.feed(20.0, "bbbb:02: ADSP: set to desired value 500000")
        assertTrue(stats.active(20.0))
        assertFalse(stats.active(19.0))
        // Earlier timestamp does not move lastS backward.
        stats.feed(15.0, "bbbb:02: ADSP: unrelated")
        assertTrue(stats.active())
    }

    @Test
    fun qleaLinkStatsSurfacesAsymmetricChannelFlushAndGuardsNaN() {
        val q = QleaLinkStats()
        assertFalse(q.feed(Double.NaN, "abcd:01: QLEA: Encoding State- STATE_ENCLEVEL_HQ5_LOSSLESS"))
        assertTrue(q.feed(10.0, "abcd:01: QLEA: Encoding State- STATE_ENCLEVEL_HQ5_LOSSLESS"))
        assertTrue(q.feed(10.0, "abcd:01: QLEA: New Packet Stats for Channel [0] flushed_pkt_cnt=0, unacked_pkt_cnt=0"))
        assertTrue(q.feed(10.0, "abcd:01: QLEA: New Packet Stats for Channel [1] flushed_pkt_cnt=0, unacked_pkt_cnt=0"))
        assertTrue(q.feed(11.0, "abcd:01: QLEA: New Packet Stats for Channel [0] flushed_pkt_cnt=0, unacked_pkt_cnt=0"))
        assertTrue(q.feed(11.0, "abcd:01: QLEA: New Packet Stats for Channel [1] flushed_pkt_cnt=20, unacked_pkt_cnt=0"))

        assertTrue(q.asymmetricFlush(11.0))
        assertEquals(20.0, q.lostImbalancePerSecond(11.0)!!, 0.01)
        val json = q.toJson(11.0)
        assertTrue(json.getBoolean("lost_asymmetric"))
        assertEquals(20.0, json.getDouble("lost_imbalance_per_s"), 0.01)

        // Future timestamp is not fresh.
        assertFalse(q.active(9.0))
    }

    @Test
    fun qlockStateValidatesSizeAndStripsDeletedMapsSuffix() {
        var threw = false
        try {
            QlockState.parse(ByteArray(64))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)

        val buf = ByteBuffer.allocate(4672).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("SHZQL01\u0000".toByteArray(Charsets.US_ASCII))
        buf.putInt(8, 8) // ABI
        buf.putInt(12, 4672) // BYTES
        buf.putInt(16, 4) // even sequence
        buf.putInt(64, 7) // applied
        buf.putInt(76, 1) // lastResult = applied
        buf.putInt(116, 0x1234) // init_miid
        buf.putInt(196, 0x43fb) // basic_miid
        buf.putInt(260, 0x43d2) // spf_enc_miid
        buf.putInt(280, 1) // trace_count
        buf.putInt(284, 1) // trace_head
        buf.putInt(288, 7) // trace seq
        buf.putInt(292, 1) // trace path = basic
        buf.putInt(296, 0x1001006) // opcode
        buf.putInt(300, 0x2010) // src
        buf.putInt(304, 0x5860) // header
        buf.putInt(308, 0x4b40) // miid
        buf.putInt(312, 0x10001f43) // pid
        buf.putInt(316, 28) // size
        buf.putInt(320, 1) // params
        buf.putInt(324, 0xac44) // payload word
        buf.putInt(1536, 2) // spf_size
        buf.put(1540, 0xab.toByte())
        buf.put(1541, 0xcd.toByte())
        buf.putInt(4612, 21) // async_rc
        buf.putInt(4620, 7) // async_ok
        assertTrue(QlockState.hasValidHeader(buf.array()))
        val parsed = QlockState.parse(buf.array())
        assertEquals(4L, parsed.sequence)
        assertEquals(7L, parsed.applied)
        assertEquals(0x1234L, parsed.initMiid)
        assertEquals(0x43fbL, parsed.basicMiid)
        assertEquals(0x43d2L, parsed.spfEncMiid)
        assertEquals(1L, parsed.traceCount)
        assertEquals(1, parsed.trace.size)
        assertEquals(0x4b40L, parsed.trace[0].miid)
        assertEquals(0xac44L, parsed.trace[0].payload[0])
        assertEquals("applied", parsed.toJson().getString("last_result"))
        assertEquals(1, parsed.toJson().getJSONArray("trace").length())
        assertEquals(2L, parsed.spfSize)
        assertEquals("abcd", parsed.spfHex)
        assertEquals(21, parsed.asyncRc)
        assertEquals(7L, parsed.asyncOk)

        val starts = QlockState.parseMapStarts(sequenceOf(
            "7a10000000-7a10004000 r--p 00000000 fd:00 123 /vendor/lib64/libar-gsl.so",
            "7a10004000-7a10008000 rw-p 00004000 fd:00 123 /vendor/lib64/libar-gsl.so (deleted)",
            "7a20000000-7a20004000 rw-p 00000000 fd:00 124 /vendor/lib64/libother.so",
        ))
        assertEquals(listOf(0x7a10004000L), starts)
    }

    @Test
    fun moduleStatusHandlesJsonNullAndCorruptPidWithoutThrowing() {
        val j = JSONObject()
            .put("module_version", JSONObject.NULL)
            .put("module_enabled", true)
            .put("helper_running", false)
            .put("old_module_present", false)
            .put("module_build", JSONObject.NULL)
            .put("module_update_pending", false)
            .put("pending_build", JSONObject.NULL)
        val parsed = ModuleStatus.fromJson(j)
        assertNull(parsed.moduleVersion)
        assertNull(parsed.moduleBuild)
        assertNull(parsed.pendingBuild)

        val tmpDir = Files.createTempDirectory("shizuka-mod-test").toFile()
        try {
            val missing = File(tmpDir, "missing.pid")
            assertNull(ModuleStatus.readHelperPid(missing))
            assertFalse(ModuleStatus.isHelperRunning(missing, tmpDir))

            val corrupt = File(tmpDir, "corrupt.pid").apply { writeText("not-a-pid\n") }
            assertNull(ModuleStatus.readHelperPid(corrupt))
            assertFalse(ModuleStatus.isHelperRunning(corrupt, tmpDir))

            val negative = File(tmpDir, "neg.pid").apply { writeText("-42\n") }
            assertNull(ModuleStatus.readHelperPid(negative))

            val valid = File(tmpDir, "ok.pid").apply { writeText("12345\n") }
            assertEquals(12345, ModuleStatus.readHelperPid(valid))
            assertFalse(ModuleStatus.isHelperRunning(valid, tmpDir))
            File(tmpDir, "12345").mkdirs()
            File(tmpDir, "12345/cmdline").writeText("shizuka-helper\u0000")
            assertTrue(ModuleStatus.isHelperRunning(valid, tmpDir))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun qualityLockSettingsSkipsMalformedEntries() {
        val parsed = QualityLockSettings.parse(
            """{"schema":1,"quality_lock":{"AA:BB:CC:DD:EE:FF":{"hq96":5},"BAD_STR":"oops","BAD_NULL":null,"BAD_ARR":[1,2]}}"""
        )
        assertEquals(5, parsed.level("AA:BB:CC:DD:EE:FF", LockMode.HQ96))
        assertEquals(1, parsed.levels.size)
    }

    @Test
    fun deviceProfileDetectSkipsMalformedSiblingDeviceJson() {
        val tmpDir = Files.createTempDirectory("shizuka-prof-test").toFile()
        try {
            val badDir = File(tmpDir, "profiles/00-bad").apply { mkdirs() }
            File(badDir, "device.json").writeText("{not valid json")
            val goodDir = File(tmpDir, "profiles/01-good").apply { mkdirs() }
            File(goodDir, "device.json").writeText(
                """{
                    "schema": 1,
                    "id": "good-device",
                    "match": {"ro.product.model": "SM-S931Z"},
                    "audio_hal_service": "vendor.audio-hal-aidl",
                    "codec_types": {"aptx_adaptive": 7, "aptx_lossless": 12},
                    "aptx_adaptive_specific1": {"hq": 4096},
                    "init_rate_codes": {"48000": 1, "bad_rate": 99}
                }"""
            )
            val detected = DeviceProfile.detect(tmpDir, property = { k -> if (k == "ro.product.model") "SM-S931Z" else "" }) { false }
            assertNotNull(detected)
            assertEquals("good-device", detected!!.id)
            assertEquals(mapOf(48000 to 1), detected.initRateCodes)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
