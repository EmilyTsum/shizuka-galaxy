// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * On-device patcher for Qualcomm WCN7850 (Hamilton ROM 2.0) Bluetooth controller
 * TLV patch firmware (`hmtbtfw20.tlv`).
 *
 * Container layout (unsigned RAM patch TLV):
 * - Byte 0: TLV type (`0x01`)
 * - Bytes 1..3: 24-bit LE body length (`size - 4`)
 * - Bytes 0x04..0x07: u32 LE total length up to the CRC-32 trailer (`size - 36`)
 * - Bytes 0x08..0x0b: u32 LE patch data + CRC length (`size - 0x48`)
 * - Bytes 0x28..(size - 36): ARMv7-M Thumb-2 patch image (loaded at VA `0x20010`)
 * - Bytes (size - 36)..(size - 33): u32 LE inverted IEEE CRC-32 over `[0x28, size - 36)`
 * - Bytes (size - 32)..(size - 1): SHA-256 digest over `[4, size - 32)`
 *
 * Patch applied (`BTFW.HAMILTON.2.0.3-00035-PATCHZ-3`, 280,368 B):
 * Sibling-CIS Pool 1 Work-Stealing (A1) for LE Audio ISO TX (`FT=7`, `Max_SDU=1712 B`).
 *
 * Root cause fixed:
 * Pool 1 holds 12 × 1,728 B SDU slots split evenly 6 + 6 across the two stereo CISes,
 * while the general heap rejects `>= 1,716 B` single allocations so `ext_pool` only holds
 * 484 B QHS-3 slots and cannot backstop `Max_PDU=856 B (BN=2)` frames. Under `FT=7`,
 * whichever earbud ramps its TX window to `cur=7` exhausts its 6 dedicated slots while
 * the peer CIS still has 4–5 slots idle, triggering `0x0658 flag=1`, 260 TX/s saturation,
 * and a persistent 15 ms (1 ISO interval) L/R phase skew latch.
 *
 * Fix:
 * - In `alloc` (`0x1316c`): when a CIS's own `main_pool` and `ext_pool` cannot satisfy
 *   a C->P allocation, walk the CIG's CIS list and borrow 1 buffer from an active sibling
 *   CIS whose `max_sdu_c2p >= this.max_sdu_c2p` and whose `main_free >= 2` (leaving at
 *   least 1 slot reserved so the sibling cannot starve).
 * - In `free` (`0x133b8`): inspect `[user_ptr - 0xc]` (the FMB owner pool pointer
 *   `owner_cis + 0x204`) even when `ext_cap == 0`; return own buffers on the fast path,
 *   return borrowed buffers directly to `owner_cis + 0x18` (after verifying sibling
 *   liveness and Pool 1 base generation), and check ROM Pool 1 bounds
 *   (`[0x0008d494](1)` / `[0x0008d498](1)`) before falling back to `ext_pool` so
 *   stale borrowed Pool 1 buffers from a disconnected sibling are dropped cleanly
 *   and can never enter `ext_pool`.
 * - In `teardown` (`0x1336c`): sync `main_cap` (`[cis + 0x28]`) to current `main_free`
 *   (`[cis + 0x20]`) immediately before calling ROM teardown `0x10062c75`, so tearing
 *   down a lending CIS while its sibling still holds a borrowed buffer never trips the
 *   ROM `queue_count == main_cap` assert (`0x10062c9f`).
 * - Pure, length-preserving, signature-checked, idempotent, and fails closed (returns
 *   input unchanged) on any other firmware build.
 */
object QualcommBtFw {
    private const val TLV_TYPE_PATCH = 0x01
    private const val HEADER_SIZE = 0x28
    private const val CRC_SIZE = 4
    private const val SHA_SIZE = 32
    private const val TRAILER_SIZE = CRC_SIZE + SHA_SIZE
    private const val HAMILTON_2_0_3_SIZE = 280_368

    private class Hunk(
        val name: String,
        val offset: Int,
        val expected: ByteArray,
        val replacement: ByteArray,
    ) {
        init {
            require(expected.size == replacement.size) { "hunk $name length mismatch" }
        }
    }

    private val HAMILTON_2_0_3_WORK_STEAL_HUNKS: List<Hunk> = listOf(
        // Redirect second LE_ISO_prepareSduBufQ OOM format string literal (0x3359d -> 0x33558 "")
        // so 0x13574..0x135eb becomes a contiguous unreferenced code cave for steal_alloc.
        Hunk(
            name = "oom-string-ptr",
            offset = 0x129b0,
            expected = hex("9d350300"),
            replacement = hex("58350300"),
        ),
        // alloc_1316c: route ext_cap == 0 empty-main-pool path to 0x131fa (steal_alloc)
        // instead of popping the empty main_pool at 0x131bc.
        Hunk(
            name = "alloc-no-ext-branch",
            offset = 0x131ce,
            expected = hex("f5d0"),
            replacement = hex("14d0"),
        ),
        // alloc_1316c: replace `movs r6, #0` at 0x131fa with `b #0x13574` (steal_alloc).
        Hunk(
            name = "alloc-steal-branch",
            offset = 0x131fa,
            expected = hex("0026"),
            replacement = hex("bbe1"),
        ),
        // teardown_1336c: route `bl #0x13564` (ROM 0x10062c75) through teardown_sync in cave3
        // so `cis->0x28 = cis->0x20` before the ROM `queue_count == main_cap` assert at 0x10062c9f.
        Hunk(
            name = "teardown-sync-branch",
            offset = 0x13370,
            expected = hex("00f0f8f8"),
            replacement = hex("0af009fd"),
        ),
        // free_133b8: always check `[user_ptr - 0xc] == cis + 0x204` first (fast path -> 0x133f0),
        // else `b.w #0x1dc70` (steal_free) to return borrowed Pool 1 buffers to their owner CIS.
        Hunk(
            name = "free-owner-dispatch",
            offset = 0x133c0,
            expected = hex("90f880020d1f98b151f80c1c04f5017081420dd0"),
            replacement = hex("0d1f51f80c6c04f50170864210d00af04fbc00bf"),
        ),
        // Cave 1 (0x13570..0x135eb): "" at 0x13570..0x13573, steal_alloc Thumb-2 routine at
        // 0x13574..0x135d9 (102 B), nop padding at 0x135da..0x135eb.
        Hunk(
            name = "cave1-steal-alloc",
            offset = 0x13570,
            expected = hex(
                "4c455f49534f5f70726570617265536475427566512e20456e71756575656420" +
                    "70464d42203078253038782053747265616d20686369436f6e6e48616e646c65" +
                    "3a202564004c455f49534f5f70726570617265536475427566512e204661696c" +
                    "656420616c6c6f63206d656d2e2046726565696e6720717565756500",
            ),
            replacement = hex(
                "00000000002695f81d213968c2eb021201eb4211d1f8a000407f00b136e601f5" +
                    "e872d1f8d431b5f834e14ff0080c93421ad0cbb1a3f1f800a84211d090f87c11" +
                    "02290dd190f8281051b1b0f83411714506d390f82010022902d300f11806f5e5" +
                    "5b68bcf1010ce2d110e600bf00bf00bf00bf00bf00bf00bf00bf00bf",
            ),
        ),
        // Cave 2 (0x1dc6e..0x1dcd3): "" at 0x1dc6e..0x1dc6f, steal_free Thumb-2 routine at
        // 0x1dc70..0x1dcc7 (88 B; verifies sibling liveness, active state==2, and Pool 1
        // base generation `pFMB >= sib->0x204`), nop padding, literal &cig_table_ptr at 0x1dcd0.
        Hunk(
            name = "cave2-steal-free",
            offset = 0x1dc6e,
            expected = hex(
                "50436f6e763a205365744d61784654205b495d204c284d53293d256428757329" +
                    "2c204c28534d293d2564287573292c206d61784654284d53293d25642c206d61" +
                    "78465428534d293d25642c206d617852544e284d53293d25642c206d61785254" +
                    "4e28534d293d",
            ),
            replacement = hex(
                "00001748016894f81d21c2eb021201eb421101f5e872d1f8d4310820934209d0" +
                    "43b1a3f1f80101f5017c664503d05b680138f3d15be091f8280060b191f87c01" +
                    "022808d1d1f8040228b1854203d301f11801f5f798bbf5f793bb00bf00bf00bf" +
                    "00bfe0350100",
            ),
        ),
        // Cave 3 (0x1dd59..0x1ddbb): "" at 0x1dd59..0x1dd5b, pool1_check Thumb-2 routine at
        // 0x1dd5c..0x1dd85 (42 B; calls ROM getters [0x0008d494](1) & [0x0008d498](1) to
        // drop any Pool 1 SRAM FMB from a disconnected sibling before ext_pool/heap fallback),
        // teardown_sync at 0x1dd86..0x1dd91 (12 B), nop padding, literals at 0x1ddb4..0x1ddbb.
        Hunk(
            name = "cave3-pool1-range-check",
            offset = 0x1dd59,
            expected = hex(
                "50436f6e763a206275696c644261736963506172616d2049534f5f696e743d25" +
                    "642c206f6e2073747265616d282564293a204e53453d25642c20424e284d5329" +
                    "3d25642c20424e28534d293d25642c20504c284d53293d25642c20504c28534d" +
                    "293d25",
            ),
            replacement = hex(
                "000000154801680120884706461448016801208847a91b814201d2f5f73bbb94" +
                    "f8800208b1f5f729bbf5f735bb90f8201080f82810f5f7e9bb00bf00bf00bf00" +
                    "bf00bf00bf00bf00bf00bf00bf00bf00bf00bf00bf00bf00bf00bf94d4080098" +
                    "d40800",
            ),
        ),
    )

    /** Validates the Qualcomm TLV container header, inverted IEEE CRC-32, and SHA-256 trailer. */
    fun validateIntegrity(fw: ByteArray) {
        if (fw.size < HEADER_SIZE + TRAILER_SIZE) throw PatchException("firmware TLV too short (${fw.size} B)")
        val type = fw[0].toInt() and 0xff
        if (type != TLV_TYPE_PATCH) throw PatchException("unexpected firmware TLV type 0x${type.toString(16)}")
        val bodyLen = (fw[1].toInt() and 0xff) or
            ((fw[2].toInt() and 0xff) shl 8) or
            ((fw[3].toInt() and 0xff) shl 16)
        if (bodyLen != fw.size - 4) {
            throw PatchException("firmware TLV length ${fw.size - 4} does not match header $bodyLen")
        }
        val crcOffset = fw.size - TRAILER_SIZE
        val shaOffset = fw.size - SHA_SIZE
        val storedCrc = readU32Le(fw, crcOffset)
        val actualCrc = invertedCrc32(fw, HEADER_SIZE, crcOffset - HEADER_SIZE)
        if (storedCrc != actualCrc) {
            throw PatchException("firmware TLV CRC-32 mismatch (stored=0x${storedCrc.toUInt().toString(16)}, computed=0x${actualCrc.toUInt().toString(16)})")
        }
        val actualSha = sha256Bytes(fw, 4, shaOffset - 4)
        for (i in 0 until SHA_SIZE) {
            if (fw[shaOffset + i] != actualSha[i]) {
                throw PatchException("firmware TLV SHA-256 trailer mismatch")
            }
        }
    }

    /** Recomputes the inverted IEEE CRC-32 and SHA-256 trailer in place. */
    fun recomputeIntegrity(fw: ByteArray) {
        if (fw.size < HEADER_SIZE + TRAILER_SIZE) throw PatchException("firmware TLV too short (${fw.size} B)")
        val crcOffset = fw.size - TRAILER_SIZE
        val shaOffset = fw.size - SHA_SIZE
        val crc = invertedCrc32(fw, HEADER_SIZE, crcOffset - HEADER_SIZE)
        writeU32Le(fw, crcOffset, crc)
        val sha = sha256Bytes(fw, 4, shaOffset - 4)
        System.arraycopy(sha, 0, fw, shaOffset, SHA_SIZE)
    }

    /**
     * Applies the WCN7850 Hamilton 2.0.3-00035 Sibling-CIS Pool 1 Work-Stealing patch when
     * [fw] matches that build's verified stock bytes. Returns a copy unchanged for other valid
     * firmware builds (e.g. Hamilton 2.0.1-00355) or if already patched.
     */
    fun patchIsoWorkStealing(fw: ByteArray): ByteArray {
        validateIntegrity(fw)
        if (fw.size != HAMILTON_2_0_3_SIZE) return fw.copyOf()
        val crcOffset = fw.size - TRAILER_SIZE
        if (readU32Le(fw, 4) != crcOffset) return fw.copyOf()
        if (HAMILTON_2_0_3_WORK_STEAL_HUNKS.all { matches(fw, it.offset, it.replacement) }) {
            return fw.copyOf()
        }
        if (!HAMILTON_2_0_3_WORK_STEAL_HUNKS.all { matches(fw, it.offset, it.expected) }) {
            return fw.copyOf()
        }
        val out = fw.copyOf()
        for (h in HAMILTON_2_0_3_WORK_STEAL_HUNKS) {
            System.arraycopy(h.replacement, 0, out, h.offset, h.replacement.size)
        }
        recomputeIntegrity(out)
        validateIntegrity(out)
        return out
    }

    private fun matches(buf: ByteArray, offset: Int, bytes: ByteArray): Boolean {
        if (offset < 0 || offset + bytes.size > buf.size) return false
        for (i in bytes.indices) {
            if (buf[offset + i] != bytes[i]) return false
        }
        return true
    }

    private fun invertedCrc32(buf: ByteArray, offset: Int, length: Int): Int {
        val crc = CRC32()
        crc.update(buf, offset, length)
        return crc.value.toInt().inv()
    }

    private fun sha256Bytes(buf: ByteArray, offset: Int, length: Int): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { update(buf, offset, length) }.digest()

    private fun readU32Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xff) or
            ((buf[offset + 1].toInt() and 0xff) shl 8) or
            ((buf[offset + 2].toInt() and 0xff) shl 16) or
            ((buf[offset + 3].toInt() and 0xff) shl 24)

    private fun writeU32Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xff).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xff).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xff).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun hex(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex length" }
        return ByteArray(s.length / 2) { i ->
            ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        }
    }
}
