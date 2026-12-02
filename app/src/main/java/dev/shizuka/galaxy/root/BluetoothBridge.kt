// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import dev.shizuka.galaxy.core.ActiveCodec
import java.lang.reflect.InvocationTargetException

/**
 * A2DP access for a root app_process (no app Context): a system context with
 * the shell package, as the old repo's codec tools do. Several A2DP calls are
 * system APIs, so they go through reflection. Call from the main looper.
 */
class BluetoothBridge private constructor(private val context: Context, val adapter: BluetoothAdapter) {
    @Volatile private var a2dp: BluetoothProfile? = null

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) a2dp = proxy
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) a2dp = null
        }
    }

    /** Asks for the A2DP proxy if we do not hold one. Returns whether it is ready now. */
    fun ensureProxy(): Boolean {
        if (a2dp != null) return true
        if (adapter.isEnabled) runCatching { adapter.getProfileProxy(context, listener, BluetoothProfile.A2DP) }
        return false
    }

    /** The single active A2DP device's current codec, or null (none, several, BT off, no proxy). */
    fun activeCodec(): ActiveCodec? {
        val proxy = a2dp ?: return null
        if (!adapter.isEnabled) return null
        val active = (call(adapter, "getActiveDevices", arrayOf(Int::class.javaPrimitiveType!!), BluetoothProfile.A2DP)
            as? Iterable<*>)?.filterIsInstance<BluetoothDevice>()?.distinct() ?: return null
        val device = active.singleOrNull() ?: return null
        if (device !in proxy.connectedDevices) return null
        val status = call(proxy, "getCodecStatus", arrayOf(BluetoothDevice::class.java), device) ?: return null
        val config = call(status, "getCodecConfig", emptyArray()) ?: return null
        fun num(name: String) = (call(config, name, emptyArray()) as Number).toLong()
        return ActiveCodec(
            address = device.address,
            name = runCatching { device.name }.getOrNull(),
            type = num("getCodecType").toInt(),
            sampleRateHz = SAMPLE_RATES[num("getSampleRate").toInt()] ?: 0,
            bitsPerSample = BITS[num("getBitsPerSample").toInt()] ?: 0,
            specific1 = num("getCodecSpecific1"),
        )
    }

    fun close() {
        a2dp?.let { runCatching { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) } }
        a2dp = null
    }

    companion object {
        // BluetoothCodecConfig flag values.
        private val SAMPLE_RATES = mapOf(0x1 to 44100, 0x2 to 48000, 0x4 to 88200, 0x8 to 96000, 0x10 to 176400, 0x20 to 192000)
        private val BITS = mapOf(0x1 to 16, 0x2 to 24, 0x4 to 32)

        /** The process-wide system context; ActivityThread.systemMain may run only once. */
        private val systemContext: Context by lazy {
            val manager = Class.forName("android.os.BluetoothServiceManager")
            Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
                .getMethod("setBluetoothServiceManager", manager)
                .invoke(null, manager.getConstructor().newInstance())
            val activityThread = Class.forName("android.app.ActivityThread")
            val thread = activityThread.getMethod("systemMain").invoke(null)
            activityThread.getMethod("getSystemContext").invoke(thread) as Context
        }

        /** Needs Looper.prepareMainLooper() first. Can be retried (early in boot the package manager may be missing). */
        fun connect(): BluetoothBridge {
            val context = systemContext.createPackageContext("com.android.shell", 0)
            val bluetooth = context.getSystemService(BluetoothManager::class.java)
                ?: throw IllegalStateException("Bluetooth service unavailable")
            val adapter = bluetooth.adapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
            return BluetoothBridge(context, adapter)
        }

        private fun call(target: Any, name: String, types: Array<Class<*>>, vararg args: Any?): Any? = try {
            target.javaClass.getMethod(name, *types).invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw (e.cause ?: e)
        }
    }
}
