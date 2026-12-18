// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.json.JSONArray
import org.json.JSONObject

/** Values that may be missing or JSON null, as Kotlin nulls. */
fun JSONObject.intOrNull(key: String): Int? = if (isNull(key)) null else (opt(key) as? Number)?.toInt()
fun JSONObject.longOrNull(key: String): Long? = if (isNull(key)) null else (opt(key) as? Number)?.toLong()
fun JSONObject.doubleOrNull(key: String): Double? = if (isNull(key)) null else (opt(key) as? Number)?.toDouble()
fun JSONObject.booleanOrNull(key: String): Boolean? = if (isNull(key)) null else opt(key) as? Boolean
fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else (opt(key) as? String)?.ifEmpty { null }
fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else optString(key, "").ifEmpty { null }

/** The array's numbers, null where an entry is null. */
fun JSONArray?.numbers(): List<Number?> = if (this == null) emptyList() else List(length()) { if (isNull(it)) null else opt(it) as? Number }
