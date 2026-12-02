// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Vendor-specific HCI commands through the hidden
 * BluetoothAdapter.sendBluetoothHciVendorSpecificCommand API. The Bluetooth
 * service allows one callback registration per process, so the helper's
 * users (controller RSSI, the feature-bit reads of qhs and controller_fw)
 * share this one, registered on first use and kept, one command at a time.
 *
 * Only read commands are sent: OCF 0x1d (controller features, empty
 * payload) and 0x3ff sub-opcode 01 (raw RSSI).
 */
object HciVendor {
    private val api = Class.forName("android.bluetooth.BluetoothAdapter\$BluetoothHciVendorSpecificCallback")
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "hci-vendor").apply { isDaemon = true } }
    private val waiting = AtomicReference<Pending?>()

    private class Pending(val ocf: Int) {
        val done = CountDownLatch(1)
        val reply = AtomicReference<ByteArray?>()
    }

    private val callback = Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, a ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === a?.get(0)
            "toString" -> "ShizukaHciVendor"
            // Runs on our executor for Bluetooth: an exception here would kill the helper.
            "onCommandComplete" -> runCatching {
                val p = waiting.get()
                if (p != null && a?.getOrNull(0) as? Int == p.ocf) {
                    p.reply.compareAndSet(null, (a.getOrNull(1) as? ByteArray)?.clone() ?: ByteArray(0))
                    p.done.countDown()
                }
            }.let { null }
            "onCommandStatus" -> runCatching {
                val p = waiting.get()
                val status = a?.getOrNull(1) as? Int
                if (p != null && a?.getOrNull(0) as? Int == p.ocf && status != null && status != 0) {
                    p.reply.compareAndSet(null, byteArrayOf(status.toByte()))
                    p.done.countDown()
                }
            }.let { null }
            else -> null
        }
    }

    private var registered: BluetoothAdapter? = null

    /**
     * Sends [ocf] with [payload] and returns the command-complete payload
     * (status first), or the one-byte status if the command failed. Throws
     * on timeout or if Bluetooth refused the command.
     */
    @Synchronized
    fun command(adapter: BluetoothAdapter, ocf: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth is not on")
        if (registered !== adapter) {
            unregister()
            val register = BluetoothAdapter::class.java.getMethod(
                "registerBluetoothHciVendorSpecificCallback", Set::class.java, Executor::class.java, api)
            invoke { register.invoke(adapter, emptySet<Int>(), executor, callback) }
            registered = adapter
        }
        val p = Pending(ocf)
        waiting.set(p)
        try {
            try {
                invoke {
                    BluetoothAdapter::class.java
                        .getMethod("sendBluetoothHciVendorSpecificCommand", Int::class.javaPrimitiveType, ByteArray::class.java)
                        .invoke(adapter, ocf, payload)
                }
            } catch (e: Throwable) {
                // A Bluetooth restart drops our registration: register again next time.
                registered = null
                throw e
            }
            if (!p.done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw TimeoutException("no reply to vendor command 0x${ocf.toString(16)}")
            return p.reply.get()!!
        } finally {
            waiting.set(null)
        }
    }

    @Synchronized
    fun unregister() {
        val adapter = registered ?: return
        registered = null
        runCatching {
            invoke { BluetoothAdapter::class.java.getMethod("unregisterBluetoothHciVendorSpecificCallback", api).invoke(adapter, callback) }
        }
    }

    private inline fun <T> invoke(block: () -> T): T = try {
        block()
    } catch (e: InvocationTargetException) {
        throw (e.cause ?: e)
    }
}
