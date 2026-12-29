// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import java.util.Locale

/**
 * Qualcomm Bluetooth controller SoC families reported via `persist.vendor.qcom.bluetooth.soc`,
 * mapped to their `/vendor/firmware` TLV firmware and board NVM file prefixes.
 */
enum class QualcommBtSoc(
    val socName: String,
    val firmwarePrefixes: List<String>,
    val nvmPrefixes: List<String>,
) {
    /** WCN7880 (Snapdragon 8 Elite Gen 5 / canoe, e.g. Galaxy Z Fold8 SM-F971B). */
    GANGES("ganges", firmwarePrefixes = listOf("gngbtfw"), nvmPrefixes = listOf("gngbtnv", "gngnv")),

    /** WCN7850 / WCN7851 (Snapdragon 8 Elite / 8 Gen 3, e.g. Galaxy S25 / S24 series). */
    HAMILTON("hamilton", firmwarePrefixes = listOf("hmtbtfw"), nvmPrefixes = listOf("hmtnv")),

    /** WCN6855 / WCN6856 (Galaxy S22 / S23 series, Z Fold4 / Fold5, Z Flip4 / Flip5, Tab S8 / S9). */
    HASTINGS("hastings", firmwarePrefixes = listOf("htbtfw", "hpbtfw"), nvmPrefixes = listOf("htnv", "hpnv")),

    /** WCN6750 (mid-range Snapdragon Galaxy models). */
    MOSELLE("moselle", firmwarePrefixes = listOf("msbtfw"), nvmPrefixes = listOf("msnv")),

    /** WCN6850 / QCA6390 (older Snapdragon Galaxy flagships). */
    CHEROKEE("cherokee", firmwarePrefixes = listOf("crbtfw"), nvmPrefixes = listOf("crnv")),

    KIWI("kiwi", firmwarePrefixes = listOf("kwbtfw"), nvmPrefixes = listOf("kwnv")),
    EVROS("evros", firmwarePrefixes = listOf("evbtfw"), nvmPrefixes = listOf("evnv"));

    val firmwarePrefix: String get() = firmwarePrefixes.first()
    val nvmPrefix: String get() = nvmPrefixes.first()

    /** True if [fileName] is a firmware TLV/MBN image belonging to this SoC family. */
    fun matchesFirmware(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return firmwarePrefixes.any { lower.startsWith(it) } && lower.endsWith(".tlv")
    }

    /** True if [fileName] is a board NVM TLV file belonging to this SoC family. */
    fun matchesNvm(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        val dot = lower.lastIndexOf('.')
        if (dot <= 0) return false
        val ext = lower.substring(dot + 1)
        return nvmPrefixes.any { lower.startsWith(it) } &&
            (ext == "bin" || (ext.length >= 2 && ext[0] == 'b' && ext.substring(1).all { it.isDigit() || it in 'a'..'f' }))
    }

    companion object {
        fun parse(soc: String?): QualcommBtSoc? =
            soc?.trim()?.lowercase(Locale.ROOT)?.let { s -> entries.firstOrNull { it.socName == s } }

        /** Discovers firmware TLV/MBN paths under [firmwareDir] (e.g. `/vendor/firmware/hpbtfw21.tlv`). */
        fun findFirmware(soc: QualcommBtSoc, firmwareDir: File, targetDir: String = "/vendor/firmware"): List<String> =
            firmwareDir.listFiles()
                ?.filter { it.isFile && soc.matchesFirmware(it.name) }
                ?.map { "$targetDir/${it.name}" }
                ?.sorted()
                .orEmpty()

        /** Discovers board NVM paths under [firmwareDir] (e.g. `/vendor/firmware/hpnv21.b9a`). */
        fun findNvms(soc: QualcommBtSoc, firmwareDir: File, targetDir: String = "/vendor/firmware"): List<String> =
            firmwareDir.listFiles()
                ?.filter { it.isFile && soc.matchesNvm(it.name) }
                ?.map { "$targetDir/${it.name}" }
                ?.sorted()
                .orEmpty()
    }
}
