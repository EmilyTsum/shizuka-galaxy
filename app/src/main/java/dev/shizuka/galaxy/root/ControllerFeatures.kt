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
 * Sends one vendor-specific HCI command with an empty payload and returns the
 * command-complete payload, through the hidden
 * BluetoothAdapter.sendBluetoothHciVendorSpecificCommand API (the old repo's
 * ControllerFeatures tool). Read-only: no other command is ever sent.
 */
object ControllerFeatures {
    fun read(adapter: BluetoothAdapter, ocf: Int, timeoutMs: Long = 5_000): ByteArray {
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth is not on")
        val api = Class.forName("android.bluetooth.BluetoothAdapter\$BluetoothHciVendorSpecificCallback")
        val done = CountDownLatch(1)
        val reply = AtomicReference<ByteArray>()
        val failure = AtomicReference<String>()
        val callback = Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, a ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === a?.get(0)
                "toString" -> "ShizukaControllerFeatures"
                "onCommandComplete" -> {
                    if (a!![0] as Int != ocf || a[1] == null) failure.compareAndSet(null, "unexpected completion ${a[0]}")
                    else reply.compareAndSet(null, (a[1] as ByteArray).clone())
                    done.countDown(); null
                }
                "onCommandStatus" -> {
                    if (a!![0] as Int != ocf) failure.compareAndSet(null, "unexpected status for ${a[0]}")
                    else if (a[1] as Int != 0) reply.compareAndSet(null, byteArrayOf((a[1] as Int).toByte()))
                    if (a[0] as Int != ocf || a[1] as Int != 0) done.countDown()
                    null
                }
                else -> { failure.compareAndSet(null, "unexpected ${method.name}"); done.countDown(); null }
            }
        }
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "hci-vendor").apply { isDaemon = true } }
        val register = BluetoothAdapter::class.java.getMethod(
            "registerBluetoothHciVendorSpecificCallback", Set::class.java, Executor::class.java, api)
        val unregister = BluetoothAdapter::class.java.getMethod("unregisterBluetoothHciVendorSpecificCallback", api)
        try {
            invoke { register.invoke(adapter, emptySet<Int>(), executor, callback) }
            try {
                invoke {
                    BluetoothAdapter::class.java
                        .getMethod("sendBluetoothHciVendorSpecificCommand", Int::class.javaPrimitiveType, ByteArray::class.java)
                        .invoke(adapter, ocf, ByteArray(0))
                }
                if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw TimeoutException("no reply to vendor command 0x${ocf.toString(16)}")
                failure.get()?.let { throw IllegalStateException(it) }
                return reply.get()
            } finally {
                runCatching { invoke { unregister.invoke(adapter, callback) } }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private inline fun <T> invoke(block: () -> T): T = try {
        block()
    } catch (e: InvocationTargetException) {
        throw (e.cause ?: e)
    }
}
