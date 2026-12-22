// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import dev.shizuka.galaxy.core.QleaPriority
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional static checks against an extracted Galaxy Z Fold8 (SM-F971B / F971BXXS5AZL5) ROM. */
class Fold8RomTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val rom = System.getenv("SHIZUKA_FOLD8_ROM_DIR")?.let(::File)
    private fun romFile(path: String) = File(rom!!, path)

    @Test
    fun qhsProfileAndGenericTagsPatchFold8Nvm() {
        assumeTrue("SHIZUKA_FOLD8_ROM_DIR not set", rom?.isDirectory == true)
        val profile = QhsProfile.parse(File(root, "profiles/samsung-sm-f971b/qhs.json").readText())
        val stock = romFile("vendor/gngbtnv20.b3f").readBytes()
        val patched = profile.patch(stock)
        assertEquals(profile.stockSha256, QhsProfile.sha256(stock))
        assertEquals(profile.patchedSha256, QhsProfile.sha256(patched))
        assertEquals(0x03.toByte(), patched[4348])
        assertEquals(0x01.toByte(), patched[4486])

        for (name in listOf("gngbtnv20.b3f", "gngbtnv20.b2e", "gngbtnv20.b4c", "gngbtnv20.b51", "gngbtnv20.b53", "gngbtnv20.bin")) {
            val raw = romFile("vendor/$name").readBytes()
            val out = QualcommNvm.enableQhs(raw)
            val entries = QualcommNvm.entries(out).associateBy { it.tag }
            assertEquals(0x03.toByte(), out[entries.getValue(161).valueOffset])
            assertEquals(0x01.toByte(), out[entries.getValue(162).valueOffset])
            if (name == "gngbtnv20.b3f") assertEquals(profile.patchedSha256, QhsProfile.sha256(out))
        }
    }

    @Test
    fun qleaDynamicPatchersAndConfigsWorkOnFold8() {
        assumeTrue("SHIZUKA_FOLD8_ROM_DIR not set", rom?.isDirectory == true)
        val profile = QleaProfile.parse(File(root, "profiles/samsung-sm-f971b/qlea.json").readText())
        assertFalse(profile.qhsHciEnabled)
        val jni = romFile("bt_apex/root/lib64/libbluetooth_jni.so").readBytes()
        val qleaJni = QleaJniPatcher.patch(jni, profile.jni)
        Elf64.validateLoads(qleaJni)

        val btao = romFile("vendor_lib64/btaudio_offload_if.so").readBytes()
        val sites = BtaoQleaPatcher.analyze(btao)
        assertEquals(listOf(0x15360L to 8, 0x1618cL to 8), sites.fmtSites)
        assertEquals(0x162d0L, sites.cfgBranchSite)
        assertEquals(21, sites.cfgBaseReg)
        assertEquals(0x80, sites.frameDurSpOffset)
        val qleaBtao = BtaoQleaPatcher.patch(btao)
        Elf64.validateLoads(qleaBtao)
        // The format hooks must compare the real frame_duration slot [sp, #0x80], not [sp, #0x68].
        assertEquals(0xb94083eaL, Elf64(qleaBtao).u32(sites.caveFileOff))
        assertEquals(0xb94083eaL, Elf64(qleaBtao).u32(sites.caveFileOff + 28))

        val xml = romFile("vendor_etc/usecaseKvManager.xml").readText()
        assertEquals(xml, profile.patchUsecaseKvManager(xml))
        val cfg = profile.patchAudioSetConfigurations(
            romFile("bt_apex/root/etc/bluetooth/le_audio/audio_set_configurations.json").readText(),
        )
        assertTrue(cfg.contains(QleaProfile.CFG_48))
        val scn = profile.patchAudioSetScenarios(
            romFile("bt_apex/root/etc/bluetooth/le_audio/audio_set_scenarios.json").readText(),
            QleaPriority.LOSSLESS_48,
        )
        assertTrue(scn.contains(QleaProfile.CFG_48))
        true
    }

    @Test
    fun builtAptxProfilePatchesFold8JniAndAospHal() {
        assumeTrue("SHIZUKA_FOLD8_ROM_DIR not set", rom?.isDirectory == true)
        val built = File(System.getenv("SHIZUKA_APT_JSON") ?: File(root, "build/native/aptx.json").path)
        assumeTrue("built aptx.json not found", built.isFile)
        val profile = AptxProfile.parse(built.readText())
        assertEquals("aosp", profile.halKind)
        val jniTarget = profile.targets.first { it.key == "jni" }
        val halTarget = profile.targets.first { it.key == "hal" }
        assertEquals("/vendor/lib64/libbluetooth_audio_session_aidl.so", halTarget.path)
        for ((target, rel) in listOf(
            jniTarget to "bt_apex/root/lib64/libbluetooth_jni.so",
            halTarget to "vendor_lib64/libbluetooth_audio_session_aidl.so",
        )) {
            val stock = romFile(rel).readBytes()
            assertEquals(target.stockSha256, AppendPatcher.sha256(stock))
            if (target == jniTarget) {
                val offloadPatch = target.edits.single { it.what == "dispatch-private-adaptive-offload-builder" }
                val after = offloadPatch.after.copyOf()
                val word = (after[0].toLong() and 0xff) or
                    ((after[1].toLong() and 0xff) shl 8) or
                    ((after[2].toLong() and 0xff) shl 16) or
                    ((after[3].toLong() and 0xff) shl 24)
                val imm = (word shr 5) and 0x7ffff
                val dest = offloadPatch.vaddr + imm * 4
                assertEquals(0x648c90L, dest)
                val stockWord = Elf64(stock).u32(Elf64(stock).fileOffset(dest, 4))
                assertEquals("mov w27, #8 at the Adaptive HD framing arm", 0x5280011bL, stockWord)
                assertTrue("private LL dispatch must stay disabled", target.edits.none { it.what.startsWith("dispatch ") })
            }
            val payload = File(built.parentFile, target.payload).readBytes()
            val result = AppendPatcher.patch(stock, payload, target, profile.metadataVa)
            Elf64.validateLoads(result.bytes, 0x4000L)
            assertTrue(result.sha256.isNotEmpty())
            val ported = AptxPort.patch(stock, payload, target, profile.metadataVa)
            assertEquals(result.sha256, ported.sha256)
            if (target == jniTarget) {
                // QLEA (layer 10) and aptX (layer 20) share libbluetooth_jni.so on the device.
                val qlea = QleaProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/qlea.json").readText())
                val qleaJni = QleaJniPatcher.patch(stock, qlea.jni)
                val composed = AppendPatcher.patch(
                    qleaJni, payload, target, profile.metadataVa, checkStockSha = false,
                )
                Elf64.validateLoads(composed.bytes, 0x4000L)
                val portedComposed = AptxPort.patch(qleaJni, payload, target, profile.metadataVa)
                Elf64.validateLoads(portedComposed.bytes, 0x4000L)
                assertEquals(composed.sha256, portedComposed.sha256)
            }
        }

        // The S25 semantic smali edits apply to the Fold8 Bluetooth.apk (7/7 classes).
        val apk = romFile("bt_apex/root/app/Bluetooth@CP2A.260605.016/Bluetooth.apk").readBytes()
        val edits = DexPatcher.parse(File(root, "profiles/samsung-sm-s931z-dzif/bluetooth-apk.json").readText())
        DexPatcher.check(ApkRewriter.read(apk, "classes.dex"), edits)
    }
}
