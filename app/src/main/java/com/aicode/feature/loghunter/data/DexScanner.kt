package com.aicode.feature.loghunter.data

import org.jf.dexlib2.DexFileFactory
import org.jf.dexlib2.Opcodes
import org.jf.dexlib2.iface.ClassDef
import org.jf.dexlib2.iface.Method
import java.io.File
import java.util.zip.ZipFile

/** 一个可被精确注入的方法 */
data class MethodEntry(
    val cls: String,
    val name: String,
    /** dex 方法描述符，例如 (Ljava/lang/String;I)Z */
    val desc: String,
    /** 方法体指令条数，用于判断「是不是有实际业务逻辑」 */
    val size: Int,
    val isStatic: Boolean
) {
    /** 唯一键，注入侧用它精确匹配 */
    val key: String get() = "$cls#$name$desc"

    /** 人类可读签名：doLogin(String, int): boolean */
    fun pretty(): String {
        val params = parseParams(desc).joinToString(", ") { prettyType(it) }
        val ret = prettyType(desc.substringAfter(')'))
        return "$name($params): $ret"
    }

    companion object {
        private fun parseParams(desc: String): List<String> {
            val body = desc.substringAfter('(').substringBeforeLast(')')
            val out = ArrayList<String>()
            var i = 0
            while (i < body.length) {
                var start = i
                while (body[i] == '[') i++
                val t = body[i]
                if (t == 'L') {
                    val end = body.indexOf(';', i)
                    out.add(body.substring(start, end + 1))
                    i = end + 1
                } else {
                    out.add(body.substring(start, i + 1))
                    i++
                }
            }
            return out
        }

        private fun prettyType(d: String): String {
            var arr = 0
            var s = d
            while (s.startsWith("[")) { arr++; s = s.substring(1) }
            val base = when (s) {
                "V" -> "void"
                "Z" -> "boolean"
                "B" -> "byte"
                "S" -> "short"
                "C" -> "char"
                "I" -> "int"
                "J" -> "long"
                "F" -> "float"
                "D" -> "double"
                else -> s.trimStart('L').trimEnd(';').substringAfterLast('/')
            }
            return base + "[]".repeat(arr)
        }
    }
}

/** 扫描结果 */
data class DexScanResult(
    val classes: List<ClassGroup>,
    val totalMethods: Int,
    val error: String? = null
)

data class ClassGroup(
    val name: String,
    val methods: List<MethodEntry>
)

/**
 * 用 dexlib2 直接从目标 APK 的 dex 里解析出「类 → 方法」清单。
 *
 * 与全量 Hook 的区别：这里是**离线解析**，不加载任何类、不执行任何代码，
 * 只为了让你能像 MT 那样**手动挑出真正关心的方法**，然后从一堆垃圾回收日志里解脱出来。
 */
object DexScanner {

    /** 默认不展示的三方 / 系统库前缀 */
    private val DEFAULT_SKIP = listOf(
        "android.", "androidx.", "android.", "java.", "javax.", "kotlin.", "kotlinx.",
        "dalvik.", "com.android.", "org.json.", "okhttp3.", "okio.", "retrofit2.",
        "io.reactivex.", "com.google.", "com.squareup.", "org.jetbrains.", "org.apache.",
        "com.bumptech.", "com.facebook.", "org.chromium.", "de.robv.", "com.aicode.feature.loghunter.",
        "top.canyie.", "org.greenrobot.", "com.tencent.smtt.", "com.alibaba.fastjson."
    )

    /** 编译器生成 / 无业务价值的方法 */
    fun isTrivial(m: MethodEntry): Boolean {
        val n = m.name
        if (n.startsWith("access$") || n.startsWith("lambda$") || n.contains("\$default") ||
            n.startsWith("\$r8$") || n.startsWith("synthetic")
        ) return true
        if (n == "<clinit>") return true
        // 编译器 / 框架固定套路
        if (n in setOf("toString", "hashCode", "equals", "clone", "finalize",
                "describeContents", "writeToParcel", "onCreate", "onStart", "onResume",
                "onPause", "onStop", "onDestroy", "onRestart", "onAttachedToWindow",
                "onDetachedFromWindow", "onConfigurationChanged", "onSaveInstanceState",
                "onRestoreInstanceState", "onActivityResult", "onRequestPermissionsResult",
                "onBackPressed", "onLowMemory", "onTrimMemory", "onNewIntent",
                "onWindowFocusChanged", "onPostResume", "onPostCreate", "onUserLeaveHint"
            )
        ) return true
        // 简单 getter / setter
        val isGetter = (n.startsWith("get") || n.startsWith("is") || n.startsWith("has")) &&
                m.desc.startsWith("()")
        val isSetter = n.startsWith("set") && m.desc.startsWith("(") &&
                m.desc.substringAfter('(').substringBeforeLast(')').let { it.length <= 3 }
        if (isGetter || isSetter) return true
        // 空方法体（只有 return）
        if (m.size <= 2) return true
        return false
    }

    /**
     * @param apkFiles 目标 APK 与其 split APK
     * @param onlyOwn  只保留与目标包名同前缀的类
     * @param hideTrivial 过滤掉编译器生成 / 生命周期 / getter-setter
     * @param minSize  方法体最小指令数（越大越偏向业务逻辑）
     */
    /**
     * P2-5 修复：旧实现用 System.getProperty("java.io.tmpdir") 取临时目录，
     * 该属性在 Android 上恒为 "/tmp"（不存在且不可写），dex 解包实际落点存疑。
     * 现由调用方传入 cacheDir（Context.cacheDir），保证可写且随缓存清理。
     */
    fun scan(
        apkFiles: List<String>,
        cacheDir: File,
        ownPackage: String,
        onlyOwn: Boolean,
        hideTrivial: Boolean,
        minSize: Int,
        progress: (String) -> Unit
    ): DexScanResult {
        return try {
            val groups = LinkedHashMap<String, ArrayList<MethodEntry>>()
            var total = 0
            val op = Opcodes.forApi(28)
            val tmpDir = File(cacheDir, "lh_dex").apply { mkdirs() }

            for (apk in apkFiles) {
                val zip = ZipFile(apk)
                val dexNames = zip.entries().toList()
                    .filter { it.name.endsWith(".dex") }
                    .map { it.name }
                    .sorted()
                for (dn in dexNames) {
                    progress("解析 $dn …")
                    val tmp = File(tmpDir, "${apk.hashCode()}_${dn.replace('/', '_')}")
                    zip.getInputStream(zip.getEntry(dn)).use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    val dex = DexFileFactory.loadDexFile(tmp, op)
                    for (cd in dex.classes) {
                        val cls = dexName(cd)
                        if (onlyOwn && !cls.startsWith("$ownPackage.")) continue
                        if (!onlyOwn && DEFAULT_SKIP.any { cls.startsWith(it) }) continue
                        val list = ArrayList<MethodEntry>()
                        for (m in cd.methods) {
                            val size = try {
                                m.implementation?.instructions?.count() ?: 0
                            } catch (_: Throwable) {
                                0
                            }
                            val e = MethodEntry(
                                cls = cls,
                                name = m.name,
                                desc = descOf(m),
                                size = size,
                                isStatic = java.lang.reflect.Modifier.isStatic(m.accessFlags)
                            )
                            if (hideTrivial && isTrivial(e)) continue
                            if (size < minSize) continue
                            list.add(e)
                        }
                        if (list.isEmpty()) continue
                        total += list.size
                        groups.getOrPut(cls) { ArrayList() }.addAll(list)
                    }
                    tmp.delete()
                }
                zip.close()
            }

            val out = groups.map { (k, v) ->
                ClassGroup(k, v.sortedWith(compareByDescending<MethodEntry> { it.size }.thenBy { it.name }))
            }.sortedBy { it.name }
            DexScanResult(out, total)
        } catch (t: Throwable) {
            DexScanResult(emptyList(), 0, t.toString())
        }
    }

    private fun dexName(cd: ClassDef): String =
        cd.type.trimStart('L').trimEnd(';').replace('/', '.')

    /** 由 dexlib2 的参数类型 / 返回类型拼出标准描述符 */
    private fun descOf(m: Method): String {
        val params = m.parameterTypes.joinToString("") { it.toString() }
        return "($params)${m.returnType}"
    }

    /** 目标应用的 APK 与 split APK 路径 */
    fun apkPaths(pkg: String, info: android.content.pm.ApplicationInfo?): List<String> {
        val out = ArrayList<String>()
        info?.sourceDir?.let { if (File(it).exists()) out.add(it) }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            info?.splitSourceDirs?.forEach { if (File(it).exists()) out.add(it) }
        }
        // 兜底：直接扫常见安装目录
        if (out.isEmpty()) {
            for (base in listOf("/data/app", "/system/app", "/system/priv-app", "/data/app-private")) {
                runCatching {
                    File(base).listFiles()?.forEach { d ->
                        if (d.name.startsWith(pkg)) {
                            d.listFiles()?.filter { it.name.endsWith(".apk") }
                                ?.forEach { out.add(it.absolutePath) }
                        }
                    }
                }
            }
        }
        return out
    }
}
