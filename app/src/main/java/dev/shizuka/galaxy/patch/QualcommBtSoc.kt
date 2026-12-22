// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import java.util.Locale

/**
 * Qualcomm Bluetooth controller SoC families used across Snapdragon Samsung Galaxy devices
 * (`persist.vendor.qcom.bluetooth.soc`).
 *
 * Maps each SoC name to its firmware TLV and board NVM filename prefixes under `/vendor/firmware/`
 * so QHS patching and `shizuka dev probe` work across Snapdragon Galaxy generations (S22/S23
 * Hastings, S24/S25/Fold6 Hamilton, Moselle, Ganges, Kiwi, Evros) without requiring a per-model
 * `qhs.json`.
 */
enum class QualcommBtSoc(
    val socName: String,
    val firmwarePrefix: String,
    val nvmPrefix: String,
) {
    /** WCN7850 (Galaxy S24 Ultra, S25 series, Z Fold6 / Flip6, Tab S10+). */
    HAMILTON("hamilton", firmwarePrefix = "hmtbtfw", nvmPrefix = "hmtnv"),

    /** WCN6855 / WCN6856 (Galaxy S22 / S23 series, Z Fold4 / Fold5, Z Flip4 / Flip5, Tab S8 / S9). */
    HASTINGS("hastings", firmwarePrefix = "htbtfw", nvmPrefix = "htnv"),

    /** WCN6750 (mid-range Snapdragon Galaxy models). */
    MOSELLE("moselle", firmwarePrefix = "msbtfw", nvmPrefix = "msnv"),

    /** WCN7851 / newer Qualcomm Bluetooth controllers (Z Fold8 uses gngbtfw/gngbtnv). */
    GANGES("ganges", firmwarePrefix = "gngbtfw", nvmPrefix = "gngbtnv"),
    KIWI("kiwi", firmwarePrefix = "kwbtfw", nvmPrefix = "kwnv"),
    EVROS("evros", firmwarePrefix = "evbtfw", nvmPrefix = "evnv");

    fun matchesFirmware(fileName: String): Boolean =
        fileName.startsWith(firmwarePrefix) && fileName.endsWith(".tlv")

    fun matchesNvm(fileName: String): Boolean =
        fileName.startsWith(nvmPrefix) && fileName.contains(".b")

    companion object {
        fun parse(soc: String?): QualcommBtSoc? =
            soc?.trim()?.lowercase(Locale.ROOT)?.let { s -> entries.firstOrNull { it.socName == s } }

        /** Discovers firmware TLV paths under [firmwareDir] (e.g. `/vendor/firmware/htbtfw20.tlv`). */
        fun findFirmware(soc: QualcommBtSoc, firmwareDir: File, targetDir: String = "/vendor/firmware"): List<String> =
            firmwareDir.listFiles()
                ?.filter { it.isFile && soc.matchesFirmware(it.name) }
                ?.map { "$targetDir/${it.name}" }
                ?.sorted()
                .orEmpty()

        /** Discovers board NVM paths under [firmwareDir] (e.g. `/vendor/firmware/htnv20.b01`). */
        fun findNvms(soc: QualcommBtSoc, firmwareDir: File, targetDir: String = "/vendor/firmware"): List<String> =
            firmwareDir.listFiles()
                ?.filter { it.isFile && soc.matchesNvm(it.name) }
                ?.map { "$targetDir/${it.name}" }
                ?.sorted()
                .orEmpty()
    }
}
