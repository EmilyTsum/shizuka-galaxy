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
 * users (controller RSSI, feature-bit reads, and QLEA QHS configuration)
 * share this one, registered on first use and kept, one command at a time.
 */
object HciVendor {
    private val api = Class.forName("android.bluetooth.BluetoothAdapter\$BluetoothHciVendorSpecificCallback")
    private val registerMethod by lazy {
        BluetoothAdapter::class.java.getMethod(
            "registerBluetoothHciVendorSpecificCallback", Set::class.java, Executor::class.java, api)
    }
    private val sendMethod by lazy {
        BluetoothAdapter::class.java.getMethod(
            "sendBluetoothHciVendorSpecificCommand", Int::class.javaPrimitiveType, ByteArray::class.java)
    }
    private val unregisterMethod by lazy {
        BluetoothAdapter::class.java.getMethod("unregisterBluetoothHciVendorSpecificCallback", api)
    }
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
    private var registeredBtPid: Int? = null

    /**
     * Sends [ocf] with [payload] and returns the command-complete payload
     * (status first), or the one-byte status if the command failed. Throws
     * on timeout or if Bluetooth refused the command.
     */
    @Synchronized
    fun command(adapter: BluetoothAdapter, ocf: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth is not on")
        val btPid = Sys.bluetoothPid()
        if (registered !== adapter || (btPid != null && btPid != registeredBtPid)) {
            unregister()
            invoke { registerMethod.invoke(adapter, emptySet<Int>(), executor, callback) }
            registered = adapter
            registeredBtPid = btPid
        }
        val p = Pending(ocf)
        waiting.set(p)
        try {
            try {
                invoke { sendMethod.invoke(adapter, ocf, payload) }
            } catch (e: Throwable) {
                // A Bluetooth restart or send error may leave the callback stale: unregister and re-register next time.
                unregister()
                throw e
            }
            if (!p.done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                unregister()
                throw TimeoutException("no reply to vendor command 0x${ocf.toString(16)}")
            }
            return p.reply.get()!!
        } finally {
            waiting.set(null)
        }
    }

    @Synchronized
    fun unregister() {
        val adapter = registered ?: return
        val btPid = Sys.bluetoothPid()
        val ok = runCatching {
            invoke { unregisterMethod.invoke(adapter, callback) }
            true
        }.getOrDefault(false)
        if (ok || !adapter.isEnabled || (btPid != null && btPid != registeredBtPid)) {
            registered = null
            registeredBtPid = null
        }
    }

    private inline fun <T> invoke(block: () -> T): T = try {
        block()
    } catch (e: InvocationTargetException) {
        throw (e.cause ?: e)
    }
}
