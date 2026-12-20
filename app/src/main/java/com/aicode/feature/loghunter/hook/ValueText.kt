package com.aicode.feature.loghunter.hook

import android.os.Bundle
import android.util.Log

/** 把任意对象转成可读文本，支持数组 / 集合 / Map / Bundle / 异常 / 递归保护。 */
object ValueText {

    private const val MAX_ITEMS = 12

    /**
     * P1-5 修复：字段反射缓存。declaredFields 对同一 Class 反复调用既贵又会产生
     * 大量临时数组；这里按类缓存一份（含继承链），字段可读性在运行时不会变。
     * 类被卸载/重定义时缓存自然失效（Class 对象本身被回收），无泄漏风险。
     */
    private val fieldsCache = java.util.concurrent.ConcurrentHashMap<Class<*>, List<java.lang.reflect.Field>>()

    private fun cachedFields(cls: Class<*>): List<java.lang.reflect.Field> =
        fieldsCache.getOrPut(cls) {
            val out = ArrayList<java.lang.reflect.Field>()
            var c: Class<*>? = cls
            val seen = HashSet<Class<*>>()
            while (c != null && c != Any::class.java && seen.add(c)) {
                out.addAll(c.declaredFields.filter { !it.name.contains('$') })
                c = c.superclass
            }
            out
        }

    fun params(args: Array<Any?>?, max: Int, maxLen: Int, deep: Boolean): String {
        if (args == null || args.isEmpty()) return ""
        val sb = StringBuilder()
        val n = minOf(args.size, max)
        for (i in 0 until n) {
            sb.append("参数").append(i + 1).append(": ")
                .append(of(args[i], maxLen, deep, 0))
            if (i != n - 1) sb.append('\n')
        }
        if (args.size > max) sb.append("\n… 其余 ").append(args.size - max).append(" 个参数已省略")
        return sb.toString()
    }

    fun of(value: Any?, maxLen: Int, deep: Boolean, depth: Int = 0): String {
        if (value == null) return "null"
        if (depth > 2) return "…"
        return try {
            when (value) {
                is String -> quote(value, maxLen)
                is CharSequence -> quote(value.toString(), maxLen)
                is Char -> "'$value'"
                is Boolean -> value.toString()
                is Number -> value.toString()
                is Throwable -> (value.javaClass.name + ": " + (value.message ?: "")).clip(maxLen)
                is Array<*> -> array(value, maxLen, deep, depth)
                is BooleanArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is ByteArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is CharArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is ShortArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is IntArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is LongArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is FloatArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is DoubleArray -> value.joinToString(", ", "[", "]").clip(maxLen)
                is Bundle -> bundle(value, maxLen, deep, depth)
                is Map<*, *> -> map(value, maxLen, deep, depth)
                is Collection<*> -> collection(value, maxLen, deep, depth)
                is Enum<*> -> value.name
                else -> custom(value, maxLen, deep, depth)
            }
        } catch (t: Throwable) {
            value.javaClass.name
        }
    }

    private fun array(arr: Array<*>, maxLen: Int, deep: Boolean, depth: Int): String {
        val sb = StringBuilder("[")
        var i = 0
        while (i < arr.size && i < MAX_ITEMS) {
            if (i > 0) sb.append(", ")
            sb.append(of(arr[i], maxLen, deep, depth + 1))
            i++
        }
        if (arr.size > MAX_ITEMS) sb.append(", …共 ").append(arr.size).append(" 项")
        sb.append("]")
        return sb.toString().clip(maxLen)
    }

    private fun collection(c: Collection<*>, maxLen: Int, deep: Boolean, depth: Int): String {
        val sb = StringBuilder(c.javaClass.simpleName).append('(').append(c.size).append(") [")
        var i = 0
        for (item in c) {
            if (i >= MAX_ITEMS) break
            if (i > 0) sb.append(", ")
            sb.append(of(item, maxLen, deep, depth + 1))
            i++
        }
        if (c.size > MAX_ITEMS) sb.append(", …")
        sb.append("]")
        return sb.toString().clip(maxLen)
    }

    private fun map(m: Map<*, *>, maxLen: Int, deep: Boolean, depth: Int): String {
        val sb = StringBuilder("Map(").append(m.size).append(") {")
        var i = 0
        for ((k, v) in m) {
            if (i >= MAX_ITEMS) break
            if (i > 0) sb.append(", ")
            sb.append(of(k, maxLen, deep, depth + 1)).append('=').append(of(v, maxLen, deep, depth + 1))
            i++
        }
        if (m.size > MAX_ITEMS) sb.append(", …")
        sb.append('}')
        return sb.toString().clip(maxLen)
    }

    private fun bundle(b: Bundle, maxLen: Int, deep: Boolean, depth: Int): String {
        val sb = StringBuilder("Bundle(").append(b.size()).append(") {")
        var i = 0
        for (k in b.keySet()) {
            if (i >= MAX_ITEMS) break
            if (i > 0) sb.append(", ")
            sb.append(k).append('=').append(of(b.get(k), maxLen, deep, depth + 1))
            i++
        }
        sb.append('}')
        return sb.toString().clip(maxLen)
    }

    private fun custom(value: Any, maxLen: Int, deep: Boolean, depth: Int): String {
        val text = try {
            value.toString()
        } catch (t: Throwable) {
            return value.javaClass.name
        }
        if (text == null) return "null"
        val defaultText = value.javaClass.name + "@" + Integer.toHexString(System.identityHashCode(value))
        if (text == defaultText || text.startsWith(value.javaClass.name + "@")) {
            if (!deep || depth >= 1) return value.javaClass.simpleName + "#" + Integer.toHexString(System.identityHashCode(value))
            return fields(value, maxLen, deep, depth)
        }
        return text.clip(maxLen)
    }

    /** toString 未重写时，退化为字段摘要 */
    private fun fields(value: Any, maxLen: Int, deep: Boolean, depth: Int): String {
        val sb = StringBuilder(value.javaClass.simpleName).append('{')
        var i = 0
        for (f in cachedFields(value.javaClass)) {
            if (i >= MAX_ITEMS) break
            val wasAccessible = f.isAccessible
            try {
                f.isAccessible = true
                if (i > 0) sb.append(", ")
                sb.append(f.name).append('=').append(of(f.get(value), maxLen, false, depth + 1))
                i++
            } catch (t: Throwable) {
                // 忽略不可读字段
            } finally {
                f.isAccessible = wasAccessible
            }
        }
        sb.append('}')
        return sb.toString().clip(maxLen)
    }

    private fun quote(s: String, maxLen: Int): String {
        val clipped = s.clip(maxLen)
        // P3-4：含换行/回车的字符串参数会破坏「一条一行」结构，后续解析/对比全乱。
        // 转义为可见文本（先转义反斜杠本身，避免与后续转义序列产生歧义）。
        val escaped = clipped.replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
        return "\"$escaped\""
    }

    private fun String.clip(maxLen: Int): String {
        if (maxLen <= 0 || length <= maxLen) return this
        return substring(0, maxLen) + "…(共" + length + "字符)"
    }

    /** 生成调用堆栈（跳过自身与 Xposed 相关帧） */
    fun stack(depth: Int): String {
        val elements = Throwable().stackTrace
        val sb = StringBuilder()
        var count = 0
        for (e in elements) {
            val cn = e.className
            if (cn.startsWith("com.aicode.feature.loghunter.hook") || cn.startsWith("de.robv.android.xposed")) continue
            if (cn.startsWith("java.lang.Thread")) continue
            if (count >= depth) break
            sb.append("    at ").append(e.className).append('.').append(e.methodName)
                .append('(').append(e.fileName ?: "未知").append(':').append(e.lineNumber).append(")\n")
            count++
        }
        return sb.toString()
    }

    fun throwText(t: Throwable?, maxLen: Int): String {
        if (t == null) return ""
        val msg = t.message
        val sb = StringBuilder(t.javaClass.name)
        if (!msg.isNullOrEmpty()) sb.append(": ").append(msg.clip(maxLen))
        sb.append('\n').append(Log.getStackTraceString(t).clip(maxLen * 4 + 512))
        return sb.toString()
    }
}
