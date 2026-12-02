// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads classic BR/EDR raw RSSI (dBm) directly from the Qualcomm Bluetooth
 * controller via the vendor-specific command used by Samsung's
 * BTM_ReadRawRSSI (OCF 0x3ff, sub-opcode 0x01 + 16-bit LE ACL handle).
 *
 * Unlike BQR (OCF 0x15e / event 0x58, blocked by BluetoothAdapter range
 * checks), OCF 0x3ff is allowed by sendBluetoothHciVendorSpecificCommand and
 * returns the live link RSSI even while the quality lock has cut the DSP
 * encoder's feedback link.
 */
class ControllerRssi(private val adapterProvider: () -> BluetoothAdapter?) {
    private val api = Class.forName("android.bluetooth.BluetoothAdapter\$BluetoothHciVendorSpecificCallback")
    private var executor = newExecutor()
    private val completion = AtomicReference<CountDownLatch?>()
    private val reply = AtomicReference<ByteArray?>()
    private val callback = Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, a ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === a?.get(0)
            "toString" -> "ShizukaControllerRssi"
            "onCommandComplete" -> {
                if (a!![0] as Int == OCF_RAW_RSSI) {
                    reply.set((a[1] as ByteArray?)?.clone())
                    completion.get()?.countDown()
                }
                null
            }
            "onCommandStatus" -> {
                if (a!![0] as Int == OCF_RAW_RSSI && a[1] as Int != 0) {
                    reply.set(byteArrayOf((a[1] as Int).toByte()))
                    completion.get()?.countDown()
                }
                null
            }
            else -> null
        }
    }

    private var registeredAdapter: BluetoothAdapter? = null
    private var cachedAddress: String? = null
    private var cachedHandle: Int? = null
    private var lastHandleLookupMs = 0L

    /** Reads raw RSSI in dBm for [address], or null if unavailable. Call off the main looper. */
    @Synchronized
    fun read(address: String): Int? {
        val adapter = adapterProvider() ?: return null
        if (!adapter.isEnabled) {
            invalidateHandle()
            return null
        }
        val handle = resolveHandle(address) ?: return null
        ensureOpen(adapter)
        val first = query(adapter, handle)
        if (first != null) return first.rssi
        // Handle may have changed after a reconnect; refresh once and retry.
        invalidateHandle()
        val refreshed = resolveHandle(address, force = true) ?: return null
        return if (refreshed != handle) query(adapter, refreshed)?.rssi else null
    }

    @Synchronized
    fun close() {
        val adapter = registeredAdapter
        registeredAdapter = null
        invalidateHandle()
        if (adapter != null) {
            runCatching {
                invoke {
                    BluetoothAdapter::class.java
                        .getMethod("unregisterBluetoothHciVendorSpecificCallback", api)
                        .invoke(adapter, callback)
                }
            }
        }
        executor.shutdownNow()
        executor = newExecutor()
    }

    private fun ensureOpen(adapter: BluetoothAdapter) {
        if (registeredAdapter === adapter) return
        if (registeredAdapter != null) close()
        if (executor.isShutdown) executor = newExecutor()
        val register = BluetoothAdapter::class.java.getMethod(
            "registerBluetoothHciVendorSpecificCallback", Set::class.java, Executor::class.java, api,
        )
        invoke { register.invoke(adapter, emptySet<Int>(), executor, callback) }
        registeredAdapter = adapter
    }

    private data class Reply(val rssi: Int?)

    /** Returns Reply(rssi) on status 0, or null on error/timeout so caller can refresh handle. */
    private fun query(adapter: BluetoothAdapter, handle: Int): Reply? {
        val payload = byteArrayOf(SUBOP_READ_RAW_RSSI, (handle and 0xff).toByte(), ((handle ushr 8) and 0xff).toByte())
        val latch = CountDownLatch(1)
        completion.set(latch)
        reply.set(null)
        val sent = runCatching {
            invoke {
                BluetoothAdapter::class.java
                    .getMethod("sendBluetoothHciVendorSpecificCommand", Int::class.javaPrimitiveType, ByteArray::class.java)
                    .invoke(adapter, OCF_RAW_RSSI, payload)
            }
        }
        if (sent.isFailure) {
            registeredAdapter = null
            return null
        }
        if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null
        val bytes = reply.get() ?: return null
        val rssi = parseRawRssi(bytes, handle) ?: return null
        return Reply(rssi)
    }

    private fun invalidateHandle() {
        cachedAddress = null
        cachedHandle = null
    }

    private fun resolveHandle(address: String, force: Boolean = false): Int? {
        val norm = address.uppercase()
        if (!force && cachedAddress == norm && cachedHandle != null) return cachedHandle
        val now = System.currentTimeMillis()
        if (!force && cachedAddress == norm && now - lastHandleLookupMs < HANDLE_RETRY_MS) return null
        lastHandleLookupMs = now
        val dump = runCatching {
            val p = ProcessBuilder("/system/bin/dumpsys", "bluetooth_manager").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
            text
        }.getOrNull() ?: return null
        val found = parseAclHandle(dump, norm)
        cachedAddress = norm
        cachedHandle = found
        return found
    }

    companion object {
        const val OCF_RAW_RSSI = 0x3ff
        private const val SUBOP_READ_RAW_RSSI: Byte = 0x01
        private const val TIMEOUT_MS = 1500L
        private const val HANDLE_RETRY_MS = 5000L

        private fun newExecutor() = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ctrl-rssi").apply { isDaemon = true }
        }

        /**
         * Parses `[status, subop=0x01, handleLo, handleHi, signedRssi]` from an
         * OCF 0x3ff command-complete reply.
         */
        fun parseRawRssi(bytes: ByteArray, expectedHandle: Int? = null): Int? {
            if (bytes.size < 5) return null
            if (bytes[0].toInt() != 0 || bytes[1] != SUBOP_READ_RAW_RSSI) return null
            val handle = (bytes[2].toInt() and 0xff) or ((bytes[3].toInt() and 0xff) shl 8)
            if (expectedHandle != null && handle != expectedHandle) return null
            val rssi = bytes[4].toInt() // signed byte in dBm
            return rssi.takeIf { it in -127..20 }
        }

        /**
         * Finds the active BR/EDR ACL handle for [address] in `dumpsys bluetooth_manager`,
         * matching `shim::acl remote_addr:xx:xx:xx:xx:c4:ad[public][BT_TRANSPORT_BR_EDR] handle:0x0003`.
         */
        fun parseAclHandle(dumpsys: String, address: String): Int? {
            val parts = address.lowercase().split(":")
            if (parts.size != 6) return null
            val tail = "${parts[4]}:${parts[5]}"
            val lineRegex = Regex(
                """shim::acl\s+remote_addr:[^ \[]*${Regex.escape(tail)}\[[^\]]*]\[BT_TRANSPORT_BR_EDR\]\s+handle:0x([0-9a-fA-F]+)""",
            )
            return lineRegex.find(dumpsys)?.groupValues?.get(1)?.toIntOrNull(16)
        }

        private inline fun <T> invoke(block: () -> T): T = try {
            block()
        } catch (e: InvocationTargetException) {
            throw (e.cause ?: e)
        }
    }
}
