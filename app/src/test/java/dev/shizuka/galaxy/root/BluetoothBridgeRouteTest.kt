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
                outputTypes = listOf(AudioDeviceInfo.TYPE_BLE_SPEAKER),
            ),
        )
        assertFalse(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = false,
                routedTypes = null,
                outputTypes = listOf(AudioDeviceInfo.TYPE_BLE_BROADCAST),
            ),
        )
    }

    @Test
    fun nonEmptyRoutedTypesTakesPrecedenceOverOutputTypes() {
        assertFalse(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = true,
                routedTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
                outputTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            ),
        )
        assertTrue(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = true,
                routedTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
                outputTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
            ),
        )
    }

    @Test
    fun emptyOrNullRoutedTypesFallsBackToOutputTypes() {
        assertTrue(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = true,
                routedTypes = null,
                outputTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLE_HEADSET),
            ),
        )
        assertTrue(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = true,
                routedTypes = emptyList(),
                outputTypes = listOf(AudioDeviceInfo.TYPE_BLE_SPEAKER),
            ),
        )
        assertFalse(
            BluetoothBridge.isLeAudioRouteActive(
                musicActive = true,
                routedTypes = emptyList(),
                outputTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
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
                    outputTypes = emptyList(),
                ),
            )
            assertTrue(
                "expected fallback output type $type to be LE Audio",
                BluetoothBridge.isLeAudioRouteActive(
                    musicActive = true,
                    routedTypes = null,
                    outputTypes = listOf(type),
                ),
            )
        }
    }

    @Test
    fun a2dpSpeakerAndUnknownReturnFalse() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_UNKNOWN,
        )) {
            assertFalse(
                "expected routed type $type not to be LE Audio",
                BluetoothBridge.isLeAudioRouteActive(
                    musicActive = true,
                    routedTypes = listOf(type),
                    outputTypes = emptyList(),
                ),
            )
            assertFalse(
                "expected fallback output type $type not to be LE Audio",
                BluetoothBridge.isLeAudioRouteActive(
                    musicActive = true,
                    routedTypes = emptyList(),
                    outputTypes = listOf(type),
                ),
            )
        }
    }
}
