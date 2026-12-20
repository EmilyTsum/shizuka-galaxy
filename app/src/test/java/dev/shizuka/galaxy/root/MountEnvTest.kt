// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MountEnvTest {
    @Test
    fun isZygiskDaemonNameMatchesKnownAndVariantDaemons() {
        assertTrue(MountEnv.isZygiskDaemonName("zygiskd"))
        assertTrue(MountEnv.isZygiskDaemonName("zygiskd64"))
        assertTrue(MountEnv.isZygiskDaemonName("rezygiskd"))
        assertTrue(MountEnv.isZygiskDaemonName("neozygiskd"))
        assertTrue(MountEnv.isZygiskDaemonName("nyazygiskd"))
        assertTrue(MountEnv.isZygiskDaemonName("custom-zygiskd64"))

        assertFalse(MountEnv.isZygiskDaemonName(""))
        assertFalse(MountEnv.isZygiskDaemonName("zygote64"))
        assertFalse(MountEnv.isZygiskDaemonName("shizuka-helper"))
        assertFalse(MountEnv.isZygiskDaemonName("com.android.bluetooth"))
    }

    @Test
    fun parseShizukaMountTargetsExtractsDistinctTargets() {
        val sample = """
            195989 79363 7:280 / /apex/com.android.bt ro - ext4 /dev/block/loop35 ro
            208805 208765 254:75 /adb/shizuka_galaxy/payload/aptx/Bluetooth.apk /apex/com.android.bt/app/Bluetooth/Bluetooth.apk rw - f2fs /dev/block/dm-75 rw
            208812 208765 254:75 /adb/shizuka_galaxy/payload/shared/libbluetooth_jni.so /apex/com.android.bt/lib64/libbluetooth_jni.so rw - f2fs /dev/block/dm-75 rw
            208813 208765 254:75 /adb/shizuka_galaxy/payload/shared/libbluetooth_jni.so /apex/com.android.bt/lib64/libbluetooth_jni.so rw - f2fs /dev/block/dm-75 rw
            malformed
        """.trimIndent()
        assertEquals(
            listOf(
                "/apex/com.android.bt/app/Bluetooth/Bluetooth.apk",
                "/apex/com.android.bt/lib64/libbluetooth_jni.so",
            ),
            MountEnv.parseShizukaMountTargets(sample),
        )
    }

    @Test
    fun filterSavedNamespacesExcludesInitZygoteNonMountAndDuplicates() {
        val c1 = MountEnv.SavedMountNs(10, "zygiskd64", 7, "mnt:[100]") // init
        val c2 = MountEnv.SavedMountNs(10, "zygiskd64", 8, "mnt:[200]") // zygote
        val c3 = MountEnv.SavedMountNs(10, "zygiskd64", 9, "mnt:[300]") // saved
        val c4 = MountEnv.SavedMountNs(11, "zygiskd64", 12, "mnt:[300]") // dup
        val c5 = MountEnv.SavedMountNs(11, "zygiskd64", 13, "net:[400]") // not mnt
        val c6 = MountEnv.SavedMountNs(12, "rezygiskd", 14, "mnt:[500]") // saved 2

        val filtered = MountEnv.filterSavedNamespaces(
            listOf(c1, c2, c3, c4, c5, c6),
            initNs = "mnt:[100]",
            zygoteNs = "mnt:[200]",
        )
        assertEquals(listOf(c3, c6), filtered)
    }

    @Test
    fun diagnosticDetectsMissingBtMountsAndFormatsSummary() {
        val ok = MountEnv.Diagnostic(
            initNs = "mnt:[1]",
            zygotePid = 100,
            zygoteNs = "mnt:[2]",
            btPid = 200,
            btNs = "mnt:[3]",
            zygiskDaemons = emptyList(),
            savedNamespaces = emptyList(),
            zygoteShizukaMounts = listOf("/apex/com.android.bt/lib64/libbluetooth_jni.so"),
            btShizukaMounts = listOf("/apex/com.android.bt/lib64/libbluetooth_jni.so"),
        )
        assertFalse(ok.umountSuspected)
        assertEquals(emptyList<String>(), ok.missingInBt)
        assertEquals("zygisk=none; bt_mounts=1/1 OK; init=mnt:[1], zygote=mnt:[2], bt=mnt:[3]", ok.probeSummary())

        val missing = ok.copy(
            zygiskDaemons = listOf(500 to "zygiskd64"),
            savedNamespaces = listOf(MountEnv.SavedMountNs(500, "zygiskd64", 9, "mnt:[99]")),
            btShizukaMounts = emptyList(),
        )
        assertTrue(missing.umountSuspected)
        assertEquals(listOf("/apex/com.android.bt/lib64/libbluetooth_jni.so"), missing.missingInBt)
        assertTrue(missing.probeSummary().contains("zygisk=zygiskd64 (saved_ns=1)"))
        assertTrue(missing.probeSummary().contains("MISSING: libbluetooth_jni.so"))
    }
}
