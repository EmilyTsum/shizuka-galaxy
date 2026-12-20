// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

/**
 * Detects which Bluetooth Audio AIDL HAL is actively registered on the device.
 *
 * Some Samsung devices (for example Galaxy S25) ship both Samsung's SEH library
 * and the AOSP session library under `/vendor/lib64/`, so checking files on disk
 * cannot tell them apart. The registered Binder service name is authoritative.
 */
object BtAudioHal {
    const val SEH_SERVICE = "vendor.samsung.hardware.bluetooth.audio.ISehBluetoothAudioProviderFactory"
    const val AOSP_SERVICE = "android.hardware.bluetooth.audio.IBluetoothAudioProviderFactory"
    const val SEH_LIB = "/vendor/lib64/libsehbluetooth_audio_session_aidl.so"
    const val AOSP_LIB = "/vendor/lib64/libbluetooth_audio_session_aidl.so"

    enum class Kind(val key: String, val libraryPath: String?) {
        SEH("seh", SEH_LIB),
        AOSP("aosp", AOSP_LIB),
        BOTH("both", null),
        UNKNOWN("unknown", null),
    }

    data class ProbeResult(
        val kind: Kind,
        val sehService: Boolean,
        val aospService: Boolean,
        val sehLibExists: Boolean,
        val aospLibExists: Boolean,
    ) {
        fun summary(): String {
            val svcs = buildList {
                if (sehService) add("seh")
                if (aospService) add("aosp")
            }.joinToString(", ")
            val libs = buildList {
                if (sehLibExists) add("seh")
                if (aospLibExists) add("aosp")
            }.joinToString(", ")
            val svcPart = if (svcs.isEmpty()) "none" else svcs
            return "${kind.key} (services=[$svcPart], libs=[$libs])"
        }
    }

    fun classifyServiceList(output: String): Kind {
        val hasSeh = SEH_SERVICE in output
        val hasAosp = AOSP_SERVICE in output
        return when {
            hasSeh && hasAosp -> Kind.BOTH
            hasSeh -> Kind.SEH
            hasAosp -> Kind.AOSP
            else -> Kind.UNKNOWN
        }
    }

    fun kindOfProfile(halKindField: String?, halTargetPath: String?): Kind =
        when (halKindField?.trim()?.lowercase(java.util.Locale.ROOT)) {
            "seh" -> Kind.SEH
            "aosp" -> Kind.AOSP
            else -> when {
                halTargetPath?.endsWith("libbluetooth_audio_session_aidl.so") == true &&
                    !halTargetPath.endsWith("libsehbluetooth_audio_session_aidl.so") -> Kind.AOSP
                halTargetPath?.endsWith("libsehbluetooth_audio_session_aidl.so") == true -> Kind.SEH
                else -> Kind.SEH
            }
        }

    fun detect(
        serviceListRunner: () -> String = {
            Sys.run("service", "list", timeoutS = 10).let { if (it.code == 0) it.text else "" }
        },
        fileExists: (String) -> Boolean = { Sys.initView(it).isFile },
    ): ProbeResult {
        val list = runCatching { serviceListRunner() }.getOrDefault("")
        val hasSeh = SEH_SERVICE in list
        val hasAosp = AOSP_SERVICE in list
        val kind = when {
            hasSeh && hasAosp -> Kind.BOTH
            hasSeh -> Kind.SEH
            hasAosp -> Kind.AOSP
            else -> Kind.UNKNOWN
        }
        return ProbeResult(
            kind = kind,
            sehService = hasSeh,
            aospService = hasAosp,
            sehLibExists = runCatching { fileExists(SEH_LIB) }.getOrDefault(false),
            aospLibExists = runCatching { fileExists(AOSP_LIB) }.getOrDefault(false),
        )
    }
}
