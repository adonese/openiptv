package dev.mohamed.openiptv.core

import org.json.JSONArray
import org.json.JSONObject

fun JSONObject.string(vararg keys: String): String {
    for (key in keys) {
        val value = optString(key).takeUnless { it == "null" }
        if (!value.isNullOrBlank()) return value
    }
    return ""
}

fun JSONObject.longOrNull(vararg keys: String): Long? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        optLong(key).takeIf { it != 0L }?.let { return it }
        optString(key).toLongOrNull()?.let { return it }
    }
    return null
}

fun JSONObject.intOrNull(vararg keys: String): Int? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        optString(key).toIntOrNull()?.let { return it }
        return optInt(key)
    }
    return null
}

fun JSONObject.doubleOrNull(vararg keys: String): Double? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        optString(key).toDoubleOrNull()?.let { return it }
        return optDouble(key).takeUnless(Double::isNaN)
    }
    return null
}

fun JSONArray.objects(): Sequence<JSONObject> = sequence {
    for (index in 0 until length()) optJSONObject(index)?.let { yield(it) }
}

fun jsonArray(raw: String): JSONArray {
    val trimmed = raw.trim()
    if (trimmed.isBlank() || trimmed == "null" || trimmed == "false") return JSONArray()
    return runCatching { JSONArray(trimmed) }.getOrElse {
        val objectValue = JSONObject(trimmed)
        objectValue.optJSONArray("data") ?: objectValue.optJSONArray("items") ?: JSONArray()
    }
}
