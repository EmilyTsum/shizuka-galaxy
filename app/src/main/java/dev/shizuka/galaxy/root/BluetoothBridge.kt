// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.CodecChoice
import java.lang.reflect.InvocationTargetException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * A2DP and LE Audio access for a root app_process (no app Context), using a
 * system context with the shell package. Several calls are system APIs, so
 * they go through cached reflection. Call from the main looper.
 */
class BluetoothBridge private constructor(
    private val context: Context,
    val adapter: BluetoothAdapter,
    private val log: (String) -> Unit = {},
) {
    private data class PendingHeadsetPolicy(
        val gen: Long,
        val device: BluetoothDevice,
        val policy: Int,
        val disconnectAfter: Boolean,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val proxies = ConcurrentHashMap<Int, BluetoothProfile>()
    private val bindRequestedAt = ConcurrentHashMap<Int, Long>()
    private val pendingTransportRunnables = mutableListOf<Runnable>()
    private val transportGeneration = AtomicLong(0L)
    @Volatile private var pendingHeadsetPolicy: PendingHeadsetPolicy? = null
    @Volatile private var closed = false
    private val a2dp: BluetoothProfile? get() = proxies[BluetoothProfile.A2DP]
    private val leAudio: BluetoothProfile? get() = proxies[PROFILE_LE_AUDIO]

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (closed) {
                runCatching { adapter.closeProfileProxy(profile, proxy) }
                return
            }
            bindRequestedAt.remove(profile)
            val prev = proxies.put(profile, proxy)
            if (prev != null && prev !== proxy) {
                runCatching { adapter.closeProfileProxy(profile, prev) }
            }
            if (profile == BluetoothProfile.HEADSET && pendingHeadsetPolicy != null) {
                handler.post(::applyPendingHeadsetPolicy)
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            proxies.remove(profile)
            bindRequestedAt.remove(profile)
            if (profile == BluetoothProfile.A2DP || profile == PROFILE_LE_AUDIO) {
                transportGeneration.incrementAndGet()
                handler.post(::cancelPendingTransport)
            }
        }
    }

    /** Asks for the A2DP and LE Audio proxies if we do not hold them. Returns whether A2DP is ready now. */
    fun ensureProxy(): Boolean {
        if (adapter.isEnabled) {
            val now = Sys.elapsedMs()
            for (p in MANAGED_PROFILES) {
                if (proxies.containsKey(p)) continue
                val last = bindRequestedAt[p]
                if (last != null && now - last < PROXY_BIND_COOLDOWN_MS) continue
                bindRequestedAt[p] = now
                val ok = runCatching { adapter.getProfileProxy(context, listener, p) }
                    .onFailure { log("proxy: getProfileProxy($p) failed: ${it.message}") }
                    .getOrDefault(false)
                if (!ok) log("proxy: getProfileProxy($p) returned false")
            }
        }
        return a2dp != null
    }

    /** Whether any app is playing music (on any route). */
    fun musicActive(): Boolean =
        runCatching { context.getSystemService(AudioManager::class.java)?.isMusicActive == true }.getOrDefault(false)

    /**
     * Whether music is actively playing and routed to a Bluetooth LE Audio output
     * device (checking [AudioManager.getDevicesForAttributes] for USAGE_MEDIA).
     * Returns false when routing cannot be confirmed so non-LE routes (USB DAC,
     * speaker, car A2DP) do not trigger false positives while LE earbuds are connected.
     */
    fun isLeAudioMusicPlaying(): Boolean = runCatching {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        val active = am.isMusicActive
        if (!active) return false
        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val routedTypes = runCatching {
            (call(am, "getDevicesForAttributes", arrayOf(AudioAttributes::class.java), mediaAttrs) as? Iterable<*>)
                ?.mapNotNull { dev ->
                    dev?.let { runCatching { (call(it, "getType", emptyArray()) as? Number)?.toInt() }.getOrNull() }
                }
        }.getOrNull()
        isLeAudioRouteActive(active, routedTypes)
    }.getOrDefault(false)

    private fun deviceName(device: BluetoothDevice): String? =
        runCatching { device.alias }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching { device.name }.getOrNull()

    fun deviceName(address: String): String? =
        runCatching { deviceName(adapter.getRemoteDevice(address.uppercase(Locale.ROOT))) }.getOrNull()

    /** Currently connected/active LE Audio device (address to name), or null. */
    fun activeLeAudioDevice(): Pair<String, String?>? {
        val proxy = leAudio ?: return null
        if (!adapter.isEnabled) return null
        val active = runCatching {
            (call(adapter, "getActiveDevices", arrayOf(Int::class.javaPrimitiveType!!), PROFILE_LE_AUDIO)
                as? Iterable<*>)?.filterIsInstance<BluetoothDevice>()?.distinct()
        }.getOrNull().orEmpty()
        val connected = runCatching { proxy.connectedDevices }.getOrNull().orEmpty()
        val dev = active.firstOrNull { it in connected } ?: connected.firstOrNull() ?: return null
        return dev.address to deviceName(dev)
    }

    private fun invokeProfileAction(profId: Int, method: String, device: BluetoothDevice): Boolean {
        val proxy = proxies[profId]
        if (proxy == null) {
            log("transport: profile $profId proxy missing for $method(${device.address})")
            return false
        }
        return runCatching {
            val res = call(proxy, method, arrayOf(BluetoothDevice::class.java), device)
            if (res == false) {
                log("transport: profile $profId $method(${device.address}) returned false")
                false
            } else {
                true
            }
        }.onFailure {
            log("transport: profile $profId $method(${device.address}) failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun isProfileConnected(profId: Int, device: BluetoothDevice): Boolean {
        val proxy = proxies[profId] ?: return false
        return runCatching {
            proxy.connectedDevices.any { it.address.equals(device.address, ignoreCase = true) }
        }.getOrDefault(false)
    }

    private fun cancelPendingTransport() {
        transportGeneration.incrementAndGet()
        pendingHeadsetPolicy = null
        for (r in pendingTransportRunnables) handler.removeCallbacks(r)
        pendingTransportRunnables.clear()
    }

    private fun applyPendingHeadsetPolicy() {
        val pending = pendingHeadsetPolicy ?: return
        if (transportGeneration.get() != pending.gen || !adapter.isEnabled) {
            pendingHeadsetPolicy = null
            return
        }
        val proxy = proxies[BluetoothProfile.HEADSET] ?: return
        pendingHeadsetPolicy = null
        val intType = Int::class.javaPrimitiveType!!
        runCatching {
            val res = call(proxy, "setConnectionPolicy", arrayOf(BluetoothDevice::class.java, intType), pending.device, pending.policy)
            if (res == false) {
                log("transport: delayed HEADSET setConnectionPolicy(${pending.device.address}, ${pending.policy}) returned false")
            } else {
                log("transport: applied delayed HEADSET setConnectionPolicy(${pending.device.address}, ${pending.policy})")
            }
        }.onFailure {
            log("transport: delayed HEADSET setConnectionPolicy(${pending.device.address}, ${pending.policy}) failed: ${it.message}")
        }
        if (pending.disconnectAfter) {
            invokeProfileAction(BluetoothProfile.HEADSET, "disconnect", pending.device)
        }
    }

    private fun postTransport(gen: Long, delayMs: Long, action: () -> Unit) {
        lateinit var r: Runnable
        r = Runnable {
            pendingTransportRunnables.remove(r)
            if (transportGeneration.get() != gen || !adapter.isEnabled) return@Runnable
            action()
        }
        pendingTransportRunnables.add(r)
        handler.postDelayed(r, delayMs)
    }

    /**
     * Switches a Dual Mode device between LE Audio preference (LE_AUDIO/VCP/BASS=100,
     * A2DP/HFP=0) and A2DP preference (A2DP/HFP=100, LE_AUDIO/VCP/BASS=0).
     * Disconnects the old transport first and schedules the new transport connect
     * asynchronously after 1500 ms (with one automatic retry after 4000 ms).
     */
    fun setTransportPolicy(address: String, preferLeAudio: Boolean): String {
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth is not on")
        if (a2dp == null || leAudio == null) {
            throw IllegalStateException("Bluetooth profile proxies are not ready yet (a2dp=${a2dp != null}, le_audio=${leAudio != null})")
        }
        cancelPendingTransport()
        val gen = transportGeneration.get()
        val device = adapter.getRemoteDevice(address.uppercase(Locale.ROOT))
        val intType = Int::class.javaPrimitiveType!!
        val lePolicy = if (preferLeAudio) POLICY_ALLOWED else POLICY_FORBIDDEN
        val brPolicy = if (preferLeAudio) POLICY_FORBIDDEN else POLICY_ALLOWED
        val targets = listOf(
            BluetoothProfile.A2DP to brPolicy,
            BluetoothProfile.HEADSET to brPolicy,
            PROFILE_LE_AUDIO to lePolicy,
            PROFILE_VOLUME_CONTROL to lePolicy,
            PROFILE_BASS to lePolicy,
        )
        var updated = 0
        for ((profId, pol) in targets) {
            val p = proxies[profId]
            if (p == null) {
                log("transport: profile $profId proxy missing for setConnectionPolicy($pol)")
                if (profId == BluetoothProfile.HEADSET) {
                    pendingHeadsetPolicy = PendingHeadsetPolicy(gen, device, pol, disconnectAfter = preferLeAudio)
                    ensureProxy()
                }
                continue
            }
            runCatching {
                val res = call(p, "setConnectionPolicy", arrayOf(BluetoothDevice::class.java, intType), device, pol)
                if (res == false) {
                    log("transport: profile $profId setConnectionPolicy(${device.address}, $pol) returned false")
                } else {
                    updated++
                }
            }.onFailure {
                log("transport: profile $profId setConnectionPolicy(${device.address}, $pol) failed: ${it.message}")
            }
        }
        if (updated == 0) {
            pendingHeadsetPolicy = null
            throw IllegalStateException("Bluetooth profile proxies rejected policy update")
        }
        // Disconnect old transport first, then connect preferred transport asynchronously.
        if (preferLeAudio) {
            invokeProfileAction(BluetoothProfile.A2DP, "disconnect", device)
            invokeProfileAction(BluetoothProfile.HEADSET, "disconnect", device)
            postTransport(gen, TRANSPORT_CONNECT_DELAY_MS) {
                if (!adapter.isEnabled) return@postTransport
                applyPendingHeadsetPolicy()
                if (!isProfileConnected(PROFILE_LE_AUDIO, device)) {
                    invokeProfileAction(PROFILE_LE_AUDIO, "connect", device)
                }
                postTransport(gen, TRANSPORT_RETRY_DELAY_MS) {
                    if (!adapter.isEnabled || isProfileConnected(PROFILE_LE_AUDIO, device)) return@postTransport
                    log("transport: retrying LE Audio connect for ${device.address}")
                    invokeProfileAction(PROFILE_LE_AUDIO, "connect", device)
                }
            }
        } else {
            // VCP (23) and BASS (29) have no disconnect(BluetoothDevice); POLICY_FORBIDDEN tears them down.
            invokeProfileAction(PROFILE_LE_AUDIO, "disconnect", device)
            postTransport(gen, TRANSPORT_CONNECT_DELAY_MS) {
                if (!adapter.isEnabled) return@postTransport
                applyPendingHeadsetPolicy()
                if (!isProfileConnected(BluetoothProfile.A2DP, device)) {
                    invokeProfileAction(BluetoothProfile.A2DP, "connect", device)
                }
                if (!isProfileConnected(BluetoothProfile.HEADSET, device)) {
                    invokeProfileAction(BluetoothProfile.HEADSET, "connect", device)
                }
                postTransport(gen, TRANSPORT_RETRY_DELAY_MS) {
                    if (!adapter.isEnabled) return@postTransport
                    applyPendingHeadsetPolicy()
                    if (!isProfileConnected(BluetoothProfile.A2DP, device)) {
                        log("transport: retrying A2DP connect for ${device.address}")
                        invokeProfileAction(BluetoothProfile.A2DP, "connect", device)
                    }
                    if (!isProfileConnected(BluetoothProfile.HEADSET, device)) {
                        log("transport: retrying HEADSET connect for ${device.address}")
                        invokeProfileAction(BluetoothProfile.HEADSET, "connect", device)
                    }
                }
            }
        }
        val mode = if (preferLeAudio) "LE Audio" else "A2DP"
        return "${device.address}: switched policy to $mode ($updated profiles)"
    }

    /** Disconnects the LE Audio profile for [address] without changing connection policy. */
    fun disconnectLeAudio(address: String): Boolean {
        if (!adapter.isEnabled) return false
        val device = adapter.getRemoteDevice(address.uppercase(Locale.ROOT))
        return invokeProfileAction(PROFILE_LE_AUDIO, "disconnect", device)
    }

    /** Connects the LE Audio profile for [address] without changing connection policy. */
    fun connectLeAudio(address: String): Boolean {
        if (!adapter.isEnabled) return false
        val device = adapter.getRemoteDevice(address.uppercase(Locale.ROOT))
        return invokeProfileAction(PROFILE_LE_AUDIO, "connect", device)
    }

    /** The first active connected A2DP device's current codec, or null (none, BT off, no proxy). */
    fun activeCodec(): ActiveCodec? {
        val proxy = a2dp ?: return null
        if (!adapter.isEnabled) return null
        val active = (call(adapter, "getActiveDevices", arrayOf(Int::class.javaPrimitiveType!!), BluetoothProfile.A2DP)
            as? Iterable<*>)?.filterIsInstance<BluetoothDevice>()?.distinct() ?: return null
        val device = active.firstOrNull { it in proxy.connectedDevices } ?: return null
        val status = call(proxy, "getCodecStatus", arrayOf(BluetoothDevice::class.java), device) ?: return null
        val config = call(status, "getCodecConfig", emptyArray()) ?: return null
        fun num(name: String) = (call(config, name, emptyArray()) as Number).toLong()
        return ActiveCodec(
            address = device.address,
            name = deviceName(device),
            type = num("getCodecType").toInt(),
            sampleRateHz = SAMPLE_RATES[num("getSampleRate").toInt()] ?: 0,
            bitsPerSample = BITS[num("getBitsPerSample").toInt()] ?: 0,
            specific1 = num("getCodecSpecific1"),
            choices = runCatching { selectable(status).map { c ->
                CodecChoice(family(c), flags(c, "getSampleRate", SAMPLE_RATES), flags(c, "getBitsPerSample", BITS))
            } }.getOrDefault(emptyList()),
            playing = runCatching {
                call(proxy, "isA2dpPlaying", arrayOf(BluetoothDevice::class.java), device) as? Boolean
            }.getOrNull() ?: false,
        )
    }

    /**
     * Asks Android to use aptX Adaptive (HQ or LL) or aptX Lossless at [rate] /
     * [bits] for the active device (ported from the old module's playback
     * tool). Android applies it asynchronously; the codec read shows the result.
     */
    fun selectCodec(family: String, mode: String, rate: Int, bits: Int) {
        val proxy = a2dp ?: throw IllegalStateException("A2DP is not connected yet")
        val device = (call(adapter, "getActiveDevices", arrayOf(Int::class.javaPrimitiveType!!), BluetoothProfile.A2DP)
            as? Iterable<*>)?.filterIsInstance<BluetoothDevice>()?.distinct()
            ?.firstOrNull { it in proxy.connectedDevices } ?: throw IllegalStateException("no active A2DP device")
        val status = call(proxy, "getCodecStatus", arrayOf(BluetoothDevice::class.java), device)
            ?: throw IllegalStateException("the device has no codec status")
        val matches = selectable(status).filter { family(it) == family }
            .filter { rate in flags(it, "getSampleRate", SAMPLE_RATES) && bits in flags(it, "getBitsPerSample", BITS) }
        val cap = matches.firstOrNull() ?: throw IllegalArgumentException("the earbuds do not offer $family at $rate Hz / $bits bit")
        val type = cap.javaClass
        val builder = Class.forName(type.name + "\$Builder").getConstructor().newInstance()
        val extended = runCatching { call(cap, "getExtendedCodecType", emptyArray()) }.getOrNull()
        if (extended != null) {
            // Keep the vendor codec identity: rebuilding it from the integer type loses it.
            val setter = builder.javaClass.methods.first {
                it.name == "setExtendedCodecType" && it.parameterTypes.size == 1 && it.parameterTypes[0].isInstance(extended)
            }
            invoke { setter.invoke(builder, extended) }
        } else {
            call(builder, "setCodecType", arrayOf(Int::class.javaPrimitiveType!!), call(cap, "getCodecType", emptyArray()))
        }
        val int = Int::class.javaPrimitiveType!!
        call(builder, "setCodecPriority", arrayOf(int), type.getField("CODEC_PRIORITY_HIGHEST").getInt(null))
        call(builder, "setSampleRate", arrayOf(int), SAMPLE_RATES.entries.first { it.value == rate }.key)
        call(builder, "setBitsPerSample", arrayOf(int), BITS.entries.first { it.value == bits }.key)
        call(builder, "setChannelMode", arrayOf(int), type.getField("CHANNEL_MODE_STEREO").getInt(null))
        val specific1 = if (family == "adaptive") (if (mode == "ll") ADAPTIVE_LL else ADAPTIVE_HQ) else 0L
        call(builder, "setCodecSpecific1", arrayOf(Long::class.javaPrimitiveType!!), specific1)
        val config = call(builder, "build", emptyArray())!!
        val accepted = call(proxy, "setCodecConfigPreference", arrayOf(BluetoothDevice::class.java, config.javaClass), device, config)
        if (accepted == false) throw IllegalStateException("Android rejected the codec preference")
    }

    /** Calls disableOptionalCodecs or enableOptionalCodecs on the first active connected A2DP device. */
    fun setOptionalCodecs(enabled: Boolean): Boolean {
        val proxy = a2dp ?: return false
        val device = (call(adapter, "getActiveDevices", arrayOf(Int::class.javaPrimitiveType!!), BluetoothProfile.A2DP)
            as? Iterable<*>)?.filterIsInstance<BluetoothDevice>()?.distinct()
            ?.firstOrNull { it in proxy.connectedDevices } ?: return false
        val method = if (enabled) "enableOptionalCodecs" else "disableOptionalCodecs"
        call(proxy, method, arrayOf(BluetoothDevice::class.java), device)
        return true
    }

    /**
     * Nudges Samsung's A2DP stack to re-report selectable codecs when an
     * earbud-initiated reconnect left mCodecsSelectableCapabilities without
     * SBC (the mandatory codec), which makes setCodecConfigPreference refuse
     * every switch. Calling disableOptionalCodecs -> enableOptionalCodecs
     * bypasses that guard and forces native bta_av_co to re-evaluate all SEPs
     * and call ReportSourceCodecState without disconnecting A2DP.
     */
    fun refreshSelectableCodecs(holdMs: Long = 1000L): Boolean {
        if (!setOptionalCodecs(false)) return false
        Thread.sleep(holdMs)
        return setOptionalCodecs(true)
    }

    fun close() {
        closed = true
        cancelPendingTransport()
        for ((id, p) in proxies.toMap()) {
            runCatching { adapter.closeProfileProxy(id, p) }
        }
        proxies.clear()
        bindRequestedAt.clear()
    }

    companion object {
        const val ADAPTIVE_HQ = 4096L
        const val ADAPTIVE_LL = 8192L
        private const val PROFILE_LE_AUDIO = 22
        private const val PROFILE_VOLUME_CONTROL = 23
        private const val PROFILE_BASS = 29
        private const val POLICY_FORBIDDEN = 0
        private const val POLICY_ALLOWED = 100
        private const val PROXY_BIND_COOLDOWN_MS = 8_000L
        private const val TRANSPORT_CONNECT_DELAY_MS = 1_500L
        private const val TRANSPORT_RETRY_DELAY_MS = 4_000L
        private val BLE_OUTPUT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
        )

        internal fun isLeAudioRouteActive(
            musicActive: Boolean,
            routedTypes: List<Int>?,
        ): Boolean {
            if (!musicActive || routedTypes.isNullOrEmpty()) return false
            return routedTypes.any { it in BLE_OUTPUT_TYPES }
        }
        private val MANAGED_PROFILES = listOf(
            BluetoothProfile.A2DP,
            BluetoothProfile.HEADSET,
            PROFILE_LE_AUDIO,
            PROFILE_VOLUME_CONTROL,
            PROFILE_BASS,
        )

        private fun selectable(status: Any): List<Any> =
            (call(status, "getCodecsSelectableCapabilities", emptyArray()) as? Iterable<*>)?.filterNotNull() ?: emptyList()

        /** "adaptive", "lossless", or the codec's own name in lower case. */
        private fun family(codec: Any): String {
            val name = runCatching {
                call(codec, "getExtendedCodecType", emptyArray())?.let { call(it, "getCodecName", emptyArray()) as? String }
            }.getOrNull() ?: runCatching { call(codec, "getCodecName", emptyArray()) as? String }.getOrNull()
                ?: CODEC_NAME_RE.find(codec.toString())?.groupValues?.get(1) ?: "codec"
            val n = name.lowercase(Locale.ROOT).replace(NON_ALNUM_RE, "")
            return when {
                "aptxlossless" in n -> "lossless"
                "aptxadaptive" in n -> "adaptive"
                else -> n
            }
        }

        private fun flags(codec: Any, getter: String, table: Map<Int, Int>): List<Int> {
            val mask = (call(codec, getter, emptyArray()) as Number).toInt()
            return table.entries.filter { mask and it.key == it.key }.map { it.value }
        }

        private inline fun <T> invoke(block: () -> T): T = try {
            block()
        } catch (e: InvocationTargetException) {
            throw (e.cause ?: e)
        }

        // BluetoothCodecConfig flag values.
        private val SAMPLE_RATES = mapOf(0x1 to 44100, 0x2 to 48000, 0x4 to 88200, 0x8 to 96000, 0x10 to 176400, 0x20 to 192000)
        private val BITS = mapOf(0x1 to 16, 0x2 to 24, 0x4 to 32)

        private var btFrameworkInitialized = false
        private var activityThreadInstance: Any? = null

        /** The process-wide system context; each one-shot framework init runs at most once. */
        private val systemContext: Context
            @Synchronized get() {
                if (!btFrameworkInitialized) {
                    val manager = Class.forName("android.os.BluetoothServiceManager")
                    Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
                        .getMethod("setBluetoothServiceManager", manager)
                        .invoke(null, manager.getConstructor().newInstance())
                    btFrameworkInitialized = true
                }
                val activityThread = Class.forName("android.app.ActivityThread")
                val thread = activityThreadInstance ?: activityThread.getMethod("systemMain").invoke(null).also {
                    activityThreadInstance = it
                }
                return activityThread.getMethod("getSystemContext").invoke(thread) as Context
            }

        /** Needs Looper.prepareMainLooper() first. Can be retried (early in boot the package manager may be missing). */
        fun connect(log: (String) -> Unit = {}): BluetoothBridge {
            val context = systemContext.createPackageContext("com.android.shell", 0)
            val bluetooth = context.getSystemService(BluetoothManager::class.java)
                ?: throw IllegalStateException("Bluetooth service unavailable")
            val adapter = bluetooth.adapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
            return BluetoothBridge(context, adapter, log)
        }

        private val CODEC_NAME_RE = Regex("codecName[:=]([^,}\\]]+)")
        private val NON_ALNUM_RE = Regex("[^a-z0-9]")

        private class MethodKey(val cls: Class<*>, val name: String, val types: Array<Class<*>>) {
            override fun equals(other: Any?) = other is MethodKey && cls == other.cls && name == other.name && types.contentEquals(other.types)
            override fun hashCode() = (cls.hashCode() * 31 + name.hashCode()) * 31 + types.contentHashCode()
        }

        private val methodCache = java.util.concurrent.ConcurrentHashMap<MethodKey, java.lang.reflect.Method>()

        private fun call(target: Any, name: String, types: Array<Class<*>>, vararg args: Any?): Any? = try {
            val cls = target.javaClass
            val key = MethodKey(cls, name, types)
            val method = methodCache.computeIfAbsent(key) { cls.getMethod(name, *types) }
            method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw (e.cause ?: e)
        }
    }
}
