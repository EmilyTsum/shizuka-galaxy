// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QualcommBtSocTest {
    @Test
    fun parseIsCaseInsensitiveAndTrims() {
        assertEquals(QualcommBtSoc.HAMILTON, QualcommBtSoc.parse(" hamilton "))
        assertEquals(QualcommBtSoc.HASTINGS, QualcommBtSoc.parse("HASTINGS"))
        assertEquals(QualcommBtSoc.MOSELLE, QualcommBtSoc.parse("moselle"))
        assertNull(QualcommBtSoc.parse("unknown"))
        assertNull(QualcommBtSoc.parse(""))
        assertNull(QualcommBtSoc.parse(null))
    }

    @Test
    fun discoversFirmwareAndBoardNvmsForSoc() {
        val dir = Files.createTempDirectory("qcom-bt-soc-test").toFile()
        try {
            listOf(
                "htbtfw20.tlv",
                "htnv20.b01",
                "htnv20.b02",
                "htnv20.bin",
                "hmtbtfw20.tlv",
                "hmtnv20.b39",
                "unrelated.bin",
            ).forEach { File(dir, it).writeBytes(byteArrayOf(0)) }

            assertEquals(
                listOf("/vendor/firmware/htbtfw20.tlv"),
                QualcommBtSoc.findFirmware(QualcommBtSoc.HASTINGS, dir),
            )
            assertEquals(
                listOf(
                    "/vendor/firmware/htnv20.b01",
                    "/vendor/firmware/htnv20.b02",
                    "/vendor/firmware/htnv20.bin",
                ),
                QualcommBtSoc.findNvms(QualcommBtSoc.HASTINGS, dir),
            )
            assertEquals(
                listOf("/vendor/firmware/hmtnv20.b39"),
                QualcommBtSoc.findNvms(QualcommBtSoc.HAMILTON, dir),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun discoversGangesFirmwareAndNvms() {
        val dir = Files.createTempDirectory("qcom-bt-ganges-test").toFile()
        try {
            listOf(
                "gngbtfw20.tlv",
                "gngbtfw20.mbn",
                "gngbtnv20.b3f",
                "gngbtnv20.b4c",
                "gngbtnv20.bin",
                "unrelated.bin",
            ).forEach { File(dir, it).writeBytes(byteArrayOf(0)) }
            assertEquals(
                listOf("/vendor/firmware/gngbtfw20.tlv"),
                QualcommBtSoc.findFirmware(QualcommBtSoc.GANGES, dir),
            )
            assertEquals(
                listOf(
                    "/vendor/firmware/gngbtnv20.b3f",
                    "/vendor/firmware/gngbtnv20.b4c",
                    "/vendor/firmware/gngbtnv20.bin",
                ),
                QualcommBtSoc.findNvms(QualcommBtSoc.GANGES, dir),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
