// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.android.tools.smali.smali.Smali
import com.android.tools.smali.smali.SmaliOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.StringWriter
import org.json.JSONException
import org.json.JSONObject

/**
 * Applies smali line edits (profiles/<device>/bluetooth-apk.json, made with
 * apktool 3.0.3) to a classes.dex. Only the edited classes are disassembled,
 * with the options apktool uses so the text matches the reviewed `before`
 * hash; they are reassembled and every other class is copied as it is. Checked
 * against the old apktool build: all 5,879 classes disassemble identically.
 */
object DexPatcher {
    class LineEdit(val line: Int, val delete: Int, val insert: String)
    class FileEdit(val path: String, val beforeSha256: String, val afterSha256: String, val edits: List<LineEdit>) {
        /** smali/com/a/B$C.smali -> Lcom/a/B$C; */
        val type: String get() = "L" + path.removePrefix("smali/").removeSuffix(".smali") + ";"
    }

    fun parse(text: String): List<FileEdit> = try {
        val j = JSONObject(text)
        require(j.getInt("schema") == 1) { "APK edit schema" }
        val files = j.getJSONArray("files")
        val list = List(files.length()) { i ->
            val f = files.getJSONObject(i)
            val path = f.getString("path")
            require(path.startsWith("smali/") && path.endsWith(".smali")) { "$path is not a smali class in classes.dex" }
            val es = f.getJSONArray("edits")
            FileEdit(path, f.getString("before_sha256"), f.getString("after_sha256"), List(es.length()) { k ->
                val e = es.getJSONObject(k)
                LineEdit(e.getInt("line"), e.getInt("delete"), e.getString("insert"))
            })
        }
        require(list.map { it.type }.toSet().size == list.size) { "duplicate class entry in APK edits" }
        list
    } catch (e: JSONException) {
        throw PatchException("invalid APK edits JSON: ${e.message}")
    }

    private fun options(api: Int) = BaksmaliOptions().apply {
        parameterRegisters = true
        localsDirective = true
        sequentialLabels = true
        debugInfo = true
        codeOffsets = false
        accessorComments = false
        implicitReferences = false
        registerInfo = 0
        apiLevel = api
    }

    fun disassemble(cls: ClassDef, api: Int): String {
        val sw = StringWriter()
        BaksmaliWriter(sw, null).use { ClassDefinition(options(api), cls).writeTo(it) }
        return sw.toString()
    }

    /** apktool's line edits: 0-based line index, applied from the last edit backwards. */
    fun applyLines(text: String, edits: List<LineEdit>): String {
        val lines = text.split(Regex("(?<=\n)")).filter { it.isNotEmpty() }.toMutableList()
        val sorted = edits.sortedBy { it.line }
        for (i in sorted.indices) {
            val e = sorted[i]
            require(e.delete >= 0) { "edit at line ${e.line} has negative delete count ${e.delete}" }
            require(e.line in 0..lines.size && e.line + e.delete <= lines.size) { "edit at line ${e.line} is outside the class" }
            if (i + 1 < sorted.size) {
                val next = sorted[i + 1]
                require(e.line + e.delete <= next.line) { "overlapping edits at lines ${e.line} and ${next.line}" }
            }
        }
        for (e in sorted.asReversed()) {
            repeat(e.delete) { lines.removeAt(e.line) }
            lines.addAll(e.line, e.insert.split(Regex("(?<=\n)")).filter { it.isNotEmpty() })
        }
        return lines.joinToString("")
    }

    private fun openDex(dex: ByteArray): Pair<Opcodes, DexBackedDexFile> {
        require(dex.size >= 8 && dex[7] == 0.toByte()) { "not a dex file" }
        val version = String(dex, 4, 3, Charsets.US_ASCII).toIntOrNull()
        require(String(dex, 0, 4, Charsets.US_ASCII) == "dex\n" && version != null) { "not a dex file" }
        return try {
            val opcodes = Opcodes.forDexVersion(version!!)
            opcodes to DexBackedDexFile(opcodes, dex)
        } catch (e: PatchException) {
            throw e
        } catch (e: Exception) {
            throw PatchException("invalid dex file: ${e.message}")
        }
    }

    private fun assembleSmali(opcodes: Opcodes, sources: List<Pair<String, File>>, out: File, label: String): Map<String, ClassDef> {
        val so = SmaliOptions().apply { apiLevel = opcodes.api; outputDexFile = out.path; jobs = 1 }
        val errBuf = ByteArrayOutputStream()
        val ok = synchronized(this) {
            val prevErr = System.err
            try {
                System.setErr(PrintStream(errBuf, true, Charsets.UTF_8.name()))
                Smali.assemble(so, sources.map { it.second.path })
            } finally {
                System.setErr(prevErr)
            }
        }
        if (!ok) {
            val rawErr = errBuf.toString(Charsets.UTF_8.name()).trim()
            val hint = rawErr.lines().take(6).joinToString(" | ").ifEmpty {
                sources.joinToString(", ") { it.first }
            }
            val failingClass = sources.firstOrNull { (_, f) -> rawErr.contains(f.name) }?.first
            val prefix = if (failingClass != null) "$label ($failingClass)" else label
            throw PatchException("$prefix: $hint")
        }
        return DexBackedDexFile(opcodes, out.readBytes()).classes.associateBy { it.type }
    }

    /** Verifies every target class in [edits] can be patched (profiled or semantic) without assembling. */
    fun check(dex: ByteArray, edits: List<FileEdit>) {
        require(edits.map { it.type }.toSet().size == edits.size) { "duplicate class entry in edits" }
        val (opcodes, file) = openDex(dex)
        val api = opcodes.api
        try {
            val classes = file.classes.associateBy { it.type }
            for (f in edits) {
                val cls = classes[f.type] ?: throw PatchException("${f.type} is not in classes.dex")
                val text = disassemble(cls, api)
                if (AppendPatcher.sha256(text.toByteArray()) == f.beforeSha256) {
                    val patched = applyLines(text, f.edits)
                    require(AppendPatcher.sha256(patched.toByteArray()) == f.afterSha256) { "${f.path}: edit result mismatch" }
                } else {
                    SemanticDexPatcher.patchClass(f.type, text)
                }
            }
        } catch (e: PatchException) {
            throw e
        } catch (e: Exception) {
            throw PatchException("dex check failed: ${e.message}")
        }
    }

    /** Returns the patched dex. [workDir] holds the temporary smali/dex files. */
    fun patch(dex: ByteArray, edits: List<FileEdit>, workDir: File): ByteArray {
        require(edits.map { it.type }.toSet().size == edits.size) { "duplicate class entry in edits" }
        val (opcodes, file) = openDex(dex)
        val api = opcodes.api

        workDir.mkdirs()
        val sources = mutableListOf<Pair<String, File>>()
        val out = File(workDir, "edited.dex")
        var succeeded = false
        try {
            val classes = file.classes.associateBy { it.type }
            for ((i, f) in edits.withIndex()) {
                val cls = classes[f.type] ?: throw PatchException("${f.type} is not in classes.dex")
                val text = disassemble(cls, api)
                val patched = if (AppendPatcher.sha256(text.toByteArray()) == f.beforeSha256) {
                    applyLines(text, f.edits).also {
                        require(AppendPatcher.sha256(it.toByteArray()) == f.afterSha256) { "${f.path}: edit result mismatch" }
                    }
                } else {
                    SemanticDexPatcher.patchClass(f.type, text)
                }
                sources += f.type to File(workDir, "c$i.smali").apply { writeText(patched) }
            }
            val edited = assembleSmali(opcodes, sources, out, "smali could not assemble the edited classes")
            require(edited.keys == edits.map { it.type }.toSet()) { "assembled classes differ from the edited ones" }

            val pool = DexPool(opcodes)
            for (cls in file.classes) pool.internClass(edited[cls.type] ?: cls)
            val store = MemoryDataStore()
            pool.writeTo(store)
            succeeded = true
            return store.data.copyOf(store.size)
        } catch (e: PatchException) {
            throw e
        } catch (e: Exception) {
            throw PatchException("dex patch failed: ${e.message}")
        } finally {
            sources.forEach { it.second.delete() }
            out.delete()
            if (!succeeded && workDir.list()?.isEmpty() == true) workDir.delete()
        }
    }

    /** Patches all classes in [SemanticDexPatcher.ALL] using semantic anchors only (for unprofiled builds/OTAs). */
    fun patchSemantic(dex: ByteArray, workDir: File): ByteArray {
        val (opcodes, file) = openDex(dex)
        val api = opcodes.api

        workDir.mkdirs()
        val sources = mutableListOf<Pair<String, File>>()
        val out = File(workDir, "semantic.dex")
        var succeeded = false
        try {
            val classes = file.classes.associateBy { it.type }
            for ((i, p) in SemanticDexPatcher.ALL.withIndex()) {
                val cls = classes[p.type] ?: throw PatchException("${p.type} is not in classes.dex")
                val text = disassemble(cls, api)
                val patched = p.apply(text)
                sources += p.type to File(workDir, "s$i.smali").apply { writeText(patched) }
            }
            val edited = assembleSmali(opcodes, sources, out, "smali could not assemble the semantically edited classes")
            require(edited.keys == SemanticDexPatcher.ALL.map { it.type }.toSet()) { "assembled classes differ from the edited ones" }

            val pool = DexPool(opcodes)
            for (cls in file.classes) pool.internClass(edited[cls.type] ?: cls)
            val store = MemoryDataStore()
            pool.writeTo(store)
            succeeded = true
            return store.data.copyOf(store.size)
        } catch (e: PatchException) {
            throw e
        } catch (e: Exception) {
            throw PatchException("semantic dex patch failed: ${e.message}")
        } finally {
            sources.forEach { it.second.delete() }
            out.delete()
            if (!succeeded && workDir.list()?.isEmpty() == true) workDir.delete()
        }
    }
}
