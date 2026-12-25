// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

import org.json.JSONObject

/** A system property the aptX feature sets while it is on. */
sealed class ManagedProperty(val name: String) {
    /** Fixed value. */
    class Value(name: String, val value: String) : ManagedProperty(name)

    /** Adds [token] to a [separator]-joined list unless it is already there. */
    class AppendToken(name: String, val token: String, val separator: String) : ManagedProperty(name)

    fun wanted(current: String): String = when (this) {
        is Value -> value
        is AppendToken -> {
            val parts = current.split(separator).filter { it.isNotEmpty() }
            if (token in parts) current else (parts + token).joinToString(separator)
        }
    }
}

/** Bluetooth.apk patch: smali line edits on the changed classes. */
data class ApkTarget(val path: String, val namespaces: List<String>, val stockSha256: String, val edits: String)

/**
 * aptx.json from tools/build-aptx.sh: the native byte edits and payloads,
 * the APK edits and the properties for one device build.
 */
data class AptxProfile(
    val backend: String,
    val metadataVa: Long,
    val targets: List<AppendTarget>,
    val apk: ApkTarget,
    val properties: List<ManagedProperty>,
    val halKind: String? = null,
) {
    companion object {
        private fun hex(s: String): Long = java.lang.Long.decode(s)
        private fun bytes(s: String): ByteArray {
            require(s.length % 2 == 0) { "odd hex string" }
            return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        private fun strings(o: JSONObject, key: String) = o.getJSONArray(key).let { a -> List(a.length()) { a.getString(it) } }
        private fun optNullableString(o: JSONObject, key: String): String? =
            if (o.isNull(key)) null else o.optString(key).ifEmpty { null }

        private fun window(w: JSONObject, edits: List<ByteEdit>): SignatureMap.Window {
            val name = w.getString("name")
            val va = hex(w.getString("va"))
            val hookEdit = edits.firstOrNull {
                it.what == name && it.vaddr == va && it.before.size >= 4 && it.before.size % 4 == 0
            }
            val (mode, prefix) = if (w.has("entry")) {
                if (w.isNull("entry")) throw PatchException("$name: entry mode must not be null")
                when (val explicit = w.getString("entry")) {
                    "hook" -> {
                        val edit = hookEdit ?: throw PatchException("$name: entry=hook has no matching hook edit")
                        SignatureMap.EntryMode.HOOK to (edit.before.size / 4)
                    }
                    "call" -> {
                        if (edits.any { it.vaddr == va }) throw PatchException("$name: entry=call conflicts with an edit at 0x${va.toString(16)}")
                        SignatureMap.EntryMode.CALL to 0
                    }
                    "none" -> SignatureMap.EntryMode.NONE to 0
                    else -> throw PatchException("$name: unknown entry mode '$explicit'")
                }
            } else {
                when {
                    name.startsWith("hook ") && hookEdit != null ->
                        SignatureMap.EntryMode.HOOK to (hookEdit.before.size / 4)
                    name.startsWith("lib ") && name.split(' ').size == 2 && edits.none { it.vaddr == va } ->
                        SignatureMap.EntryMode.CALL to 0
                    else -> SignatureMap.EntryMode.NONE to 0
                }
            }
            return SignatureMap.Window(name, w.getString("function"), va, w.getString("hex"), mode, prefix)
        }

        private fun port(p: JSONObject, edits: List<ByteEdit>): AptxPort.Spec {
            fun range(x: JSONObject) = AptxPort.Range(optNullableString(x, "what") ?: "lib table", hex(x.getString("vaddr")), x.optInt("words", x.optInt("count")))
            val windows = p.getJSONArray("windows").let { a ->
                List(a.length()) { i -> window(a.getJSONObject(i), edits) }
            }
            val got = p.getJSONArray("got").let { a ->
                List(a.length()) { i -> a.getJSONObject(i).let { AptxPort.GotSlot(it.getString("name"), it.getString("symbol"), hex(it.getString("va"))) } }
            }
            val relocate = p.getJSONArray("relocate").let { a -> List(a.length()) { range(a.getJSONObject(it)) } }
            return AptxPort.Spec(windows, got, relocate, p.optJSONObject("lib_table")?.let(::range))
        }

        fun parse(text: String): AptxProfile {
            val j = JSONObject(text)
            require(j.getInt("schema") == 1) { "aptx.json schema" }
            val targets = j.getJSONArray("targets").let { a ->
                List(a.length()) { i ->
                    val t = a.getJSONObject(i)
                    val edits = t.getJSONArray("edits").let { e ->
                        List(e.length()) { k ->
                            val x = e.getJSONObject(k)
                            ByteEdit(x.getString("what"), hex(x.getString("vaddr")), bytes(x.getString("before")), bytes(x.getString("after")))
                        }
                    }
                    AppendTarget(
                        key = t.getString("key"),
                        path = t.getString("path"),
                        namespaces = strings(t, "namespaces"),
                        stockSha256 = t.getString("stock_sha256"),
                        testedPatchedSha256 = optNullableString(t, "tested_patched_sha256"),
                        payload = t.getString("payload"),
                        payloadSha256 = t.getString("payload_sha256"),
                        edits = edits,
                        port = t.optJSONObject("port")?.let { port(it, edits) },
                    )
                }
            }
            val apk = j.getJSONObject("apk").let {
                ApkTarget(it.getString("path"), strings(it, "namespaces"), it.getString("stock_sha256"), it.getString("edits"))
            }
            val props = j.getJSONArray("properties").let { a ->
                List(a.length()) { i ->
                    val p = a.getJSONObject(i)
                    if (p.has("append_token")) ManagedProperty.AppendToken(p.getString("name"), p.getString("append_token"), p.getString("separator"))
                    else ManagedProperty.Value(p.getString("name"), p.getString("value"))
                }
            }
            val all = targets.map { it.path } + apk.path
            require(all.toSet().size == all.size) { "duplicate target path" }
            require((targets.flatMap { it.namespaces } + apk.namespaces).all { it == "init" || it == "zygote" }) { "unknown namespace" }
            return AptxProfile(
                backend = j.getString("backend"),
                metadataVa = hex(j.getString("metadata_va")),
                targets = targets,
                apk = apk,
                properties = props,
                halKind = optNullableString(j, "hal_kind"),
            )
        }
    }
}
