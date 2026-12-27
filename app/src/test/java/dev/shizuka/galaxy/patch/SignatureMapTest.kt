// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SignatureMapTest {
    private data class Sym(val name: String, val start: Int, val words: Int)

    private fun hexWords(hex: String) = LongArray(hex.length / 8) { hex.substring(it * 8, it * 8 + 8).toLong(16) }

    private fun wordsHex(words: LongArray) = words.joinToString("") { it.toString(16).padStart(8, '0') }

    private val llSelectableS25 = hexWords(
        "d503233ff800865ed10443ffa90b7bfda90c6ffca90d67faa90e5ff8a90f57f6a9104ff4" +
            "9102c3fdd53bd0595280b06990ffcfdb910e8f7bf9401728aa0103f3",
    )
    private val llSelectableFold8 = hexWords(
        "d503233ff800865ed10443ffa90b7bfda90c6ffca90d67faa90e5ff8a90f57f6a9104ff4" +
            "9102c3fdd53bd0595280b10990ffcfdb91116b7bf9401728aa0103f3",
    )
    private val llMsgSendS25 = hexWords(
        "d503233ff800865ed10483ffa90c7bfda90d6ffca90e67faa90f5ff8a90f57f6a9114ff4" +
            "910303fdd53bd048aa0003f3aa0103f5f90003e82a1f03e0aa1303e1",
    )
    private val llMsgSendFold8 = hexWords(
        "d503233ff800865ed10503ffa90e7bfda90f6ffca91067faa9115ff8a91257f6a9134ff4" +
            "910383fdd53bd048aa0003f3aa0103f5f90003e82a1f03e0aa1303e1",
    )
    private val findPeerS25 = hexWords(
        "d503245faa0003e8b940002b7940082cb8440d0aaa0803e9794009086b0b015f7a4c0100" +
            "54000180b9449008b94000297949280a7940082b4a0901084a0b0149",
    )
    private val findPeerFold8 = hexWords(
        "d503245faa0003e8b940002b7940082cb8440d0aaa0803e9794009086b0b015f7a4c0100" +
            "54000260b9449008b94000297949280a7940082b6b09011f7a4b0140",
    )

    /** Minimal synthetic ELF64 with `.text` at 0x1000 and optional `.dynsym` / `.dynstr`. */
    private fun makeElf(text: LongArray, symbols: List<Sym> = emptyList()): ByteArray {
        val textOff = 0x1000
        val textVa = 0x1000L
        val textBytes = ByteArray(text.size * 4)
        val tb = ByteBuffer.wrap(textBytes).order(ByteOrder.LITTLE_ENDIAN)
        text.forEachIndexed { i, w -> tb.putInt(i * 4, w.toInt()) }

        val hasSymbols = symbols.isNotEmpty()
        val dynstrBytes: ByteArray
        val dynsymBytes: ByteArray
        if (hasSymbols) {
            val ds = ByteArrayOutputStream()
            ds.write(0)
            val nameOffsets = IntArray(symbols.size)
            symbols.forEachIndexed { i, s ->
                nameOffsets[i] = ds.size()
                ds.write(s.name.toByteArray(Charsets.UTF_8))
                ds.write(0)
            }
            dynstrBytes = ds.toByteArray()
            dynsymBytes = ByteArray((symbols.size + 1) * Elf64.SYM_SIZE)
            val db = ByteBuffer.wrap(dynsymBytes).order(ByteOrder.LITTLE_ENDIAN)
            symbols.forEachIndexed { i, s ->
                val o = (i + 1) * Elf64.SYM_SIZE
                db.putInt(o, nameOffsets[i])
                db.put(o + 4, 0x12) // STB_GLOBAL | STT_FUNC
                db.putShort(o + 6, 1)
                db.putLong(o + 8, textVa + 4L * s.start)
                db.putLong(o + 16, 4L * s.words)
            }
        } else {
            dynstrBytes = ByteArray(0)
            dynsymBytes = ByteArray(0)
        }

        val names = buildList {
            add(".text")
            if (hasSymbols) {
                add(".dynsym")
                add(".dynstr")
            }
            add(".shstrtab")
        }
        val ss = ByteArrayOutputStream()
        ss.write(0)
        val shNameOff = HashMap<String, Int>()
        names.forEach { n ->
            shNameOff[n] = ss.size()
            ss.write(n.toByteArray(Charsets.UTF_8))
            ss.write(0)
        }
        val shstrBytes = ss.toByteArray()

        var off = textOff + textBytes.size
        off = (off + 7) and -8
        val dynsymOff = off
        if (hasSymbols) off += dynsymBytes.size
        val dynstrOff = off
        if (hasSymbols) off += dynstrBytes.size
        val shstrOff = off
        off += shstrBytes.size
        val shoff = (off + 7) and -8
        val shnum = 3 + if (hasSymbols) 2 else 0
        val shstrndx = shnum - 1
        val total = shoff + shnum * Elf64.SH_SIZE
        val raw = ByteArray(total)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)

        b.putInt(0, 0x464c457f)
        raw[4] = 2
        raw[5] = 1
        raw[6] = 1
        b.putShort(16, Elf64.ET_DYN.toShort())
        b.putShort(18, Elf64.EM_AARCH64.toShort())
        b.putInt(20, 1)
        b.putLong(0x20, 64L)
        b.putLong(0x28, shoff.toLong())
        b.putShort(0x34, 64.toShort())
        b.putShort(0x36, Elf64.PH_SIZE.toShort())
        b.putShort(0x38, 1)
        b.putShort(0x3a, Elf64.SH_SIZE.toShort())
        b.putShort(0x3c, shnum.toShort())
        b.putShort(0x3e, shstrndx.toShort())

        val ph = 64
        b.putInt(ph, Elf64.PT_LOAD)
        b.putInt(ph + 4, 5)
        b.putLong(ph + 8, 0L)
        b.putLong(ph + 16, 0L)
        b.putLong(ph + 24, 0L)
        b.putLong(ph + 32, total.toLong())
        b.putLong(ph + 40, total.toLong())
        b.putLong(ph + 48, 0x1000L)

        System.arraycopy(textBytes, 0, raw, textOff, textBytes.size)
        if (hasSymbols) {
            System.arraycopy(dynsymBytes, 0, raw, dynsymOff, dynsymBytes.size)
            System.arraycopy(dynstrBytes, 0, raw, dynstrOff, dynstrBytes.size)
        }
        System.arraycopy(shstrBytes, 0, raw, shstrOff, shstrBytes.size)

        fun shdr(
            index: Int, name: String, type: Int, flags: Long, addr: Long, offset: Int, size: Int,
            link: Int = 0, info: Int = 0, align: Long = 1, entsize: Long = 0,
        ) {
            val o = shoff + index * Elf64.SH_SIZE
            b.putInt(o, shNameOff.getValue(name))
            b.putInt(o + 4, type)
            b.putLong(o + 8, flags)
            b.putLong(o + 16, addr)
            b.putLong(o + 24, offset.toLong())
            b.putLong(o + 32, size.toLong())
            b.putInt(o + 40, link)
            b.putInt(o + 44, info)
            b.putLong(o + 48, align)
            b.putLong(o + 56, entsize)
        }
        shdr(1, ".text", Elf64.SHT_PROGBITS, 6, textVa, textOff, textBytes.size, align = 4)
        var idx = 2
        if (hasSymbols) {
            val dynstrIdx = idx + 1
            shdr(idx, ".dynsym", 11, 2, 0, dynsymOff, dynsymBytes.size, link = dynstrIdx, info = 1, align = 8, entsize = 24)
            shdr(idx + 1, ".dynstr", 3, 2, 0, dynstrOff, dynstrBytes.size)
            idx += 2
        }
        shdr(idx, ".shstrtab", 3, 0, 0, shstrOff, shstrBytes.size)
        return raw
    }

    private fun hookWindow(name: String, templateVa: Long, template: LongArray) = SignatureMap.Window(
        name = name,
        function = "fn",
        templateVa = templateVa,
        hex = wordsHex(template),
        entryMode = SignatureMap.EntryMode.HOOK,
        hookPrefixWords = 2,
    )

    private fun assertNoMatch(elf: Elf64, w: SignatureMap.Window, expect: String = "${w.name}: 0 matches") {
        val err = runCatching { SignatureMap.match(elf, listOf(w)) }.exceptionOrNull()
        assertTrue("expected PatchException, got $err", err is PatchException)
        assertTrue("message was ${err!!.message}", err.message!!.contains(expect))
    }

    @Test
    fun hookWindowFallsBackToSymbolWhenLineNumberImmediateDiffers() {
        val w = hookWindow("hook ll_selectable", 0x64af14L, llSelectableS25)
        val res = SignatureMap.match(Elf64(makeElf(llSelectableFold8, listOf(Sym("fn", 0, 16)))), listOf(w))
        assertEquals(0x1000L, res.addresses[w.templateVa])
        assertEquals(0x1004L, res.addresses[w.templateVa + 4])
        assertEquals(0x1008L, res.addresses[w.templateVa + 8])
        assertEquals(setOf(w.templateVa, w.templateVa + 4, w.templateVa + 8), res.addresses.keys)
        assertEquals(setOf(w.templateVa, w.templateVa + 4), res.covered)
    }

    @Test
    fun hookWindowFallsBackToSymbolWhenStackLayoutDiffers() {
        val w = hookWindow("hook ll_msg_send", 0x9b85fcL, llMsgSendS25)
        val res = SignatureMap.match(Elf64(makeElf(llMsgSendFold8, listOf(Sym("fn", 0, 16)))), listOf(w))
        assertEquals(0x1000L, res.addresses[w.templateVa])
        assertEquals(0x1004L, res.addresses[w.templateVa + 4])
        assertEquals(0x1008L, res.addresses[w.templateVa + 8])
        assertEquals(setOf(w.templateVa, w.templateVa + 4, w.templateVa + 8), res.addresses.keys)
        assertEquals(setOf(w.templateVa, w.templateVa + 4), res.covered)
    }

    @Test
    fun hookWindowRefusesChangedPrefixInstructions() {
        for (i in 0..1) {
            val words = llSelectableS25.copyOf()
            words[i] = words[i] xor 1L
            val w = hookWindow("hook ll_selectable", 0x64af14L, llSelectableS25)
            assertNoMatch(Elf64(makeElf(words, listOf(Sym("fn", 0, 16)))), w)
            assertEquals("prefix +${4 * i}", 0x5280b069L, w.words[11])
        }
    }

    @Test
    fun hookWindowRefusesReturnAddressOutsideFunction() {
        val w = hookWindow("hook ll_selectable", 0x64af14L, llSelectableS25)
        // 8 bytes < 12: the trampoline's return to +8 is outside the function.
        assertNoMatch(Elf64(makeElf(llSelectableS25.copyOfRange(0, 2), listOf(Sym("fn", 0, 2)))), w)
    }

    @Test
    fun callWindowFallsBackToUniqueSymbolWithoutCoveringInstructions() {
        val w = SignatureMap.Window(
            name = "lib find_peer",
            function = "fn",
            templateVa = 0x654d68L,
            hex = wordsHex(findPeerS25),
            entryMode = SignatureMap.EntryMode.CALL,
        )
        val res = SignatureMap.match(Elf64(makeElf(findPeerFold8, listOf(Sym("fn", 0, 16)))), listOf(w))
        assertEquals(mapOf(w.templateVa to 0x1000L), res.addresses)
        assertTrue(res.covered.isEmpty())
    }

    @Test
    fun interiorWindowRequiresExactFullMatch() {
        val template = longArrayOf(0xaa0103f3L, 0xd503201fL, 0x9102c3fdL, 0x5280b069L)
        val changed = template.copyOf().also { it[3] = it[3] xor 1L }
        val w = SignatureMap.Window(
            name = "dispatch hal site",
            function = "fn",
            templateVa = 0x1000L,
            hex = wordsHex(template),
        )
        assertEquals(SignatureMap.EntryMode.NONE, w.entryMode)
        assertNoMatch(Elf64(makeElf(changed, listOf(Sym("fn", 0, 4)))), w)
    }

    @Test
    fun strippedElfUsesExactTextFallbackForEntryWindows() {
        val hook = hookWindow("hook ll_selectable", 0x64af14L, llSelectableS25)
        val call = SignatureMap.Window(
            name = "lib find_peer",
            function = "fn",
            templateVa = 0x654d68L,
            hex = wordsHex(findPeerS25),
            entryMode = SignatureMap.EntryMode.CALL,
        )
        val exactHook = SignatureMap.match(Elf64(makeElf(llSelectableS25)), listOf(hook))
        assertEquals(0x1000L + 4L * 11, exactHook.addresses[hook.templateVa + 4L * 11])
        assertEquals((0 until 16).map { hook.templateVa + 4L * it }.toSet(), exactHook.covered)
        val exactCall = SignatureMap.match(Elf64(makeElf(findPeerS25)), listOf(call))
        assertEquals(0x1000L + 4L * 15, exactCall.addresses[call.templateVa + 4L * 15])
        assertEquals(16, exactCall.covered.size)

        assertNoMatch(Elf64(makeElf(llSelectableFold8)), hook, ".text fallback")
        assertNoMatch(Elf64(makeElf(findPeerFold8)), call, ".text fallback")
    }

    @Test
    fun ambiguousFullMatchesAreRefused() {
        val duplicated = llSelectableS25 + llSelectableS25
        val interior = SignatureMap.Window("patch dup", "fn", 0x64af14L, wordsHex(llSelectableS25))
        assertNoMatch(Elf64(makeElf(duplicated, listOf(Sym("fn", 0, 32)))), interior, "2 matches")
        val hook = hookWindow("hook ll_selectable", 0x64af14L, llSelectableS25)
        assertNoMatch(Elf64(makeElf(duplicated)), hook, "2 matches in .text fallback")
    }

    private fun windowJson(name: String, va: String, entry: String? = null, words: Int = 4): String {
        val entryField = if (entry == null) "" else ",\"entry\":\"$entry\""
        return "{\"name\":\"$name\",\"function\":\"fn\",\"va\":\"$va\",\"hex\":\"${"0".repeat(8 * words)}\"$entryField}"
    }

    private fun editJson(what: String, vaddr: String, bytes: Int): String {
        val hex = "ab".repeat(bytes)
        return "{\"what\":\"$what\",\"vaddr\":\"$vaddr\",\"before\":\"$hex\",\"after\":\"$hex\"}"
    }

    private fun minimalProfileJson(windows: List<String>, edits: List<String>): String = """
        {
          "schema": 1,
          "backend": "test",
          "metadata_va": "0x200000",
          "targets": [{
            "key": "jni",
            "path": "/vendor/lib64/libbluetooth_jni.so",
            "namespaces": ["zygote"],
            "stock_sha256": "aa",
            "payload": "p.elf",
            "payload_sha256": "bb",
            "edits": [${edits.joinToString(",")}],
            "port": {
              "windows": [${windows.joinToString(",")}],
              "got": [],
              "relocate": []
            }
          }],
          "apk": {
            "path": "/apex/com.android.bt/app/Bluetooth/Bluetooth.apk",
            "namespaces": ["zygote"],
            "stock_sha256": "cc",
            "edits": "bluetooth-apk.json"
          },
          "properties": []
        }
    """.trimIndent()

    @Test
    fun aptxProfileClassifiesLegacyAndExplicitEntryModes() {
        val windows = listOf(
            windowJson("hook legacy edited", "0x100"),
            windowJson("hook legacy unedited", "0x140"),
            windowJson("hook legacy wrong va", "0x180"),
            windowJson("lib find_peer", "0x1c0"),
            windowJson("lib peer_cache adrp, lib peer_cache use", "0x200"),
            windowJson("lib edited at entry", "0x240"),
            windowJson("dispatch hal site", "0x280"),
            windowJson("patch enable-hd-slot+0", "0x2c0"),
            windowJson("hook explicit edited", "0x300", entry = "hook"),
            windowJson("lib explicit call", "0x3c0", entry = "call"),
            windowJson("hook explicit call", "0x400", entry = "call"),
            windowJson("hook explicit none", "0x440", entry = "none"),
            windowJson("lib explicit none", "0x480", entry = "none"),
        )
        val edits = listOf(
            editJson("hook legacy edited", "0x100", 8),
            editJson("hook legacy wrong va", "0x184", 8),
            editJson("patch inside lib entry", "0x240", 4),
            editJson("hook explicit edited", "0x300", 12),
        )
        val profile = AptxProfile.parse(minimalProfileJson(windows, edits))
        val byName = profile.targets.single().port!!.windows.associateBy { it.name }
        fun check(name: String, mode: SignatureMap.EntryMode, prefix: Int = 0) {
            val w = byName.getValue(name)
            assertEquals("$name mode", mode, w.entryMode)
            assertEquals("$name prefix", prefix, w.hookPrefixWords)
        }
        check("hook legacy edited", SignatureMap.EntryMode.HOOK, 2)
        check("hook legacy unedited", SignatureMap.EntryMode.NONE)
        check("hook legacy wrong va", SignatureMap.EntryMode.NONE)
        check("lib find_peer", SignatureMap.EntryMode.CALL)
        check("lib peer_cache adrp, lib peer_cache use", SignatureMap.EntryMode.NONE)
        check("lib edited at entry", SignatureMap.EntryMode.NONE)
        check("dispatch hal site", SignatureMap.EntryMode.NONE)
        check("patch enable-hd-slot+0", SignatureMap.EntryMode.NONE)
        check("hook explicit edited", SignatureMap.EntryMode.HOOK, 3)
        check("lib explicit call", SignatureMap.EntryMode.CALL)
        check("hook explicit call", SignatureMap.EntryMode.CALL)
        check("hook explicit none", SignatureMap.EntryMode.NONE)
        check("lib explicit none", SignatureMap.EntryMode.NONE)
    }

    @Test
    fun aptxProfileClassifiesExistingProfileWindowStructures() {
        val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
        for (rel in listOf(
            "profiles/samsung-sm-s931z-dzif/aptx.json",
            "profiles/samsung-sm-f971b/aptx.json",
            "profiles/samsung-scg23/aptx.json",
        )) {
            val src = JSONObject(File(root, rel).readText())
            val targets = src.getJSONArray("targets")
            val target = (0 until targets.length()).map { targets.getJSONObject(it) }.first { it.getString("key") == "jni" }
            val srcWindows = target.getJSONObject("signatures").getJSONArray("windows")
            val windows = JSONArray()
            val edits = JSONArray()
            for (i in 0 until srcWindows.length()) {
                val w = srcWindows.getJSONObject(i)
                val name = w.getString("name")
                val va = w.getString("va")
                windows.put(
                    JSONObject()
                        .put("name", name)
                        .put("function", w.getString("function"))
                        .put("va", va)
                        .put("hex", w.getString("hex")),
                )
                if (name.startsWith("hook ")) {
                    edits.put(
                        JSONObject()
                            .put("what", name)
                            .put("vaddr", va)
                            .put("before", "ab".repeat(8))
                            .put("after", "ab".repeat(8)),
                    )
                }
            }
            val json = JSONObject()
                .put("schema", 1)
                .put("backend", "test")
                .put("metadata_va", "0x200000")
                .put(
                    "targets",
                    JSONArray().put(
                        JSONObject()
                            .put("key", "jni")
                            .put("path", "/vendor/lib64/libbluetooth_jni.so")
                            .put("namespaces", JSONArray().put("zygote"))
                            .put("stock_sha256", "aa")
                            .put("payload", "p.elf")
                            .put("payload_sha256", "bb")
                            .put("edits", edits)
                            .put(
                                "port",
                                JSONObject()
                                    .put("windows", windows)
                                    .put("got", JSONArray())
                                    .put("relocate", JSONArray()),
                            ),
                    ),
                )
                .put(
                    "apk",
                    JSONObject()
                        .put("path", "/apex/com.android.bt/app/Bluetooth/Bluetooth.apk")
                        .put("namespaces", JSONArray().put("zygote"))
                        .put("stock_sha256", "cc")
                        .put("edits", "bluetooth-apk.json"),
                )
                .put("properties", JSONArray())
            val parsed = AptxProfile.parse(json.toString())
            var hooks = 0
            var calls = 0
            var none = 0
            for (w in parsed.targets.single().port!!.windows) {
                when {
                    w.name.startsWith("hook ") -> {
                        assertEquals("$rel ${w.name}", SignatureMap.EntryMode.HOOK, w.entryMode)
                        assertEquals("$rel ${w.name}", 2, w.hookPrefixWords)
                        hooks++
                    }
                    w.name.startsWith("lib ") && w.name.split(' ').size == 2 -> {
                        assertEquals("$rel ${w.name}", SignatureMap.EntryMode.CALL, w.entryMode)
                        assertEquals("$rel ${w.name}", 0, w.hookPrefixWords)
                        calls++
                    }
                    else -> {
                        assertEquals("$rel ${w.name}", SignatureMap.EntryMode.NONE, w.entryMode)
                        assertEquals("$rel ${w.name}", 0, w.hookPrefixWords)
                        none++
                    }
                }
            }
            assertTrue("$rel: hooks=$hooks calls=$calls none=$none", hooks > 0 && calls > 0 && none > 0)
        }
    }

    @Test
    fun hookEntryRejectsInteriorMatchWhenPrefixShifted() {
        val shifted = longArrayOf(0xd503201fL) + llSelectableS25 // leading nop shifts match to f.value + 4
        val elf = Elf64(makeElf(shifted, listOf(Sym("shifted_fn", 0, shifted.size))))
        val w = SignatureMap.Window(
            name = "hook ll_selectable",
            function = "shifted_fn",
            templateVa = 0x64af14L,
            hex = wordsHex(llSelectableS25),
            entryMode = SignatureMap.EntryMode.HOOK,
            hookPrefixWords = 2,
        )
        val ex = try {
            SignatureMap.match(elf, listOf(w))
            throw AssertionError("expected PatchException for shifted hook entry")
        } catch (e: PatchException) {
            e
        }
        assertTrue(ex.message.orEmpty(), ex.message!!.contains("hook ll_selectable: 0 matches"))
    }

    @Test
    fun entryFallbackRejectsUnalignedOrNonExecutableSymbols() {
        val elf = Elf64(makeElf(findPeerFold8, listOf(Sym("ok_fn", 0, findPeerFold8.size))))
        val wCall = SignatureMap.Window(
            name = "lib find_peer",
            function = "bad_fn",
            templateVa = 0x700000L,
            hex = wordsHex(findPeerS25),
            entryMode = SignatureMap.EntryMode.CALL,
        )
        val wHook = SignatureMap.Window(
            name = "hook ll_selectable",
            function = "bad_fn",
            templateVa = 0x64af14L,
            hex = wordsHex(llSelectableS25),
            entryMode = SignatureMap.EntryMode.HOOK,
            hookPrefixWords = 2,
        )
        // Unaligned symbol
        for (w in listOf(wCall, wHook)) {
            val syms = mapOf("bad_fn" to Elf64.Symbol("bad_fn", 0x1002L, 1, 64L, 0x12))
            try {
                SignatureMap.match(elf, listOf(w), syms)
                throw AssertionError("expected PatchException for unaligned ${w.name}")
            } catch (_: PatchException) {
            }
        }
        // Out-of-file / non-executable address
        for (w in listOf(wCall, wHook)) {
            val syms = mapOf("bad_fn" to Elf64.Symbol("bad_fn", 0x900000L, 1, 64L, 0x12))
            try {
                SignatureMap.match(elf, listOf(w), syms)
                throw AssertionError("expected PatchException for out-of-range ${w.name}")
            } catch (_: PatchException) {
            }
        }
    }

    @Test
    fun aptxProfileRejectsInvalidExplicitEntryModes() {
        fun buildJson(entryValue: Any?, includeEdit: Boolean): String {
            val w = JSONObject()
                .put("name", "hook sample")
                .put("function", "sample_fn")
                .put("va", "0x1000")
                .put("hex", wordsHex(llSelectableS25))
                .put("entry", entryValue ?: JSONObject.NULL)
            val edits = JSONArray()
            if (includeEdit) {
                edits.put(
                    JSONObject()
                        .put("what", "hook sample")
                        .put("vaddr", "0x1000")
                        .put("before", "3f2303d55e8600f8")
                        .put("after", "5f2403d514000001"),
                )
            }
            return JSONObject()
                .put("schema", 1)
                .put("backend", "test")
                .put("metadata_va", "0x200000")
                .put(
                    "targets",
                    JSONArray().put(
                        JSONObject()
                            .put("key", "jni")
                            .put("path", "/apex/com.android.bt/lib64/libbluetooth_jni.so")
                            .put("namespaces", JSONArray().put("zygote"))
                            .put("stock_sha256", "aa")
                            .put("payload", "p.elf")
                            .put("payload_sha256", "bb")
                            .put("edits", edits)
                            .put(
                                "port",
                                JSONObject()
                                    .put("windows", JSONArray().put(w))
                                    .put("got", JSONArray())
                                    .put("relocate", JSONArray()),
                            ),
                    ),
                )
                .put(
                    "apk",
                    JSONObject()
                        .put("path", "/apex/com.android.bt/app/Bluetooth/Bluetooth.apk")
                        .put("namespaces", JSONArray().put("zygote"))
                        .put("stock_sha256", "cc")
                        .put("edits", "bluetooth-apk.json"),
                )
                .put("properties", JSONArray())
                .toString()
        }

        for (case in listOf(
            Triple(null, true, "null entry"),
            Triple("bogus", true, "unknown entry"),
            Triple("hook", false, "entry=hook without matching edit"),
        )) {
            try {
                AptxProfile.parse(buildJson(case.first, case.second))
                throw AssertionError("expected PatchException for ${case.third}")
            } catch (_: PatchException) {
            }
        }
    }
}
