package com.aicode.feature.loghunter.common

import org.json.JSONArray
import org.json.JSONObject

/** 极简 JSON 读取辅助，避免引入第三方序列化库（Hook 进程内同样可用）。 */

internal fun JSONObject.str(key: String, def: String): String =
    if (has(key) && !isNull(key)) optString(key, def) else def

internal fun JSONObject.integer(key: String, def: Int): Int =
    if (has(key) && !isNull(key)) optInt(key, def) else def

internal fun JSONObject.real(key: String, def: Float): Float =
    if (has(key) && !isNull(key)) optDouble(key, def.toDouble()).toFloat() else def

internal fun JSONObject.bool(key: String, def: Boolean): Boolean =
    if (has(key) && !isNull(key)) optBoolean(key, def) else def

internal fun JSONObject.strList(key: String): List<String> {
    val arr = optJSONArray(key) ?: return emptyList()
    val out = ArrayList<String>(arr.length())
    var i = 0
    while (i < arr.length()) {
        val v = arr.optString(i)
        if (!v.isNullOrEmpty()) out.add(v)
        i++
    }
    return out
}

internal fun putList(obj: JSONObject, key: String, list: List<String>) {
    val arr = JSONArray()
    list.forEach { arr.put(it) }
    obj.put(key, arr)
}

internal fun String.splitLines(): List<String> =
    split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

internal fun String.toLinesText(): String = splitLines().joinToString("\n")
