// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothBridgeRouteTest {
    @Test
    fun returnsFalseWhenMusicNotActive() {
        assertFalse(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = false,
                routedTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            ),
        )
        assertFalse(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = false,
                routedTypes = null,
            ),
        )
    }

    @Test
    fun emptyOrNullRoutedTypesReturnsFalse() {
        assertFalse(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = true,
                routedTypes = null,
            ),
        )
        assertFalse(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = true,
                routedTypes = emptyList(),
            ),
        )
    }

    @Test
    fun bleHeadsetSpeakerAndBroadcastReturnTrue() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
        )) {
            assertTrue(
                "expected routed type $type to be LE Audio",
                BluetoothBridge.isLeAudioRouteActive(
                    musicActive = true,
                    routedTypes = listOf(type),
                ),
            )
        }
    }

    @Test
    fun a2dpSpeakerUsbAndUnknownReturnFalse() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_UNKNOWN,
        )) {
            assertFalse(
                "expected routed type $type not to be LE Audio",
                BluetoothBridge.isLeAudioRouteActive(
                    musicActive = true,
                    routedTypes = listOf(type),
                ),
            )
        }
    }
}
