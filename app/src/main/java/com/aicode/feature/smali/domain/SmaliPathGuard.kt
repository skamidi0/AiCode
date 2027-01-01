package com.aicode.feature.smali.domain

import java.io.File

/**
 * 文件操作路径安全：所有输入/输出都必须落在应用允许的工作根内，
 * 拒绝 `..` 逃逸、绝对路径逃逸、符号链接逃逸与危险文件名。
 *
 * 纯 JVM 实现（仅依赖 java.io），便于单测。
 */
object SmaliPathGuard {

    /** 校验 [target] 规范化（解析符号链接）后位于 [root] 之内；否则抛 [SmaliPatchException] PATH_ESCAPE。 */
    fun assertWithin(root: File, target: File): File {
        val canonicalRoot = root.canonicalFile
        val canonicalTarget = target.canonicalFile
        val rootPath = canonicalRoot.absolutePath.trimEnd(File.separatorChar)
        val targetPath = canonicalTarget.absolutePath.trimEnd(File.separatorChar)
        val inside = targetPath == rootPath ||
            targetPath.startsWith(rootPath + File.separatorChar)
        if (!inside) {
            throw SmaliPatchException(
                SmaliErrorCode.PATH_ESCAPE,
                "路径越界：${target.absolutePath} 不在允许的工作目录 ${canonicalRoot.absolutePath} 内。"
            )
        }
        return canonicalTarget
    }

    fun isWithin(root: File, target: File): Boolean = runCatching {
        assertWithin(root, target)
        true
    }.getOrDefault(false)

    /**
     * 校验用户给的 smali 相对路径（如 `com/foo/Bar.smali`）：
     * 不允许绝对路径、`..` 段、反斜杠/盘符等逃逸形态。返回规范化后的 `/` 相对路径。
     */
    fun validateRelativeSmaliPath(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "smaliPath 不能为空" }
        if (trimmed.contains('\\')) {
            throw SmaliPatchException(SmaliErrorCode.PATH_ESCAPE, "smaliPath 不允许反斜杠：$raw")
        }
        if (trimmed.startsWith("/") || trimmed.matches(Regex("^[a-zA-Z]:.*"))) {
            throw SmaliPatchException(SmaliErrorCode.PATH_ESCAPE, "smaliPath 不允许绝对路径：$raw")
        }
        val normalized = trimmed.split('/').filter { it.isNotEmpty() }.joinToString("/")
        if (normalized == ".." || normalized.startsWith("../") ||
            normalized.contains("/../") || normalized.endsWith("/..")
        ) {
            throw SmaliPatchException(SmaliErrorCode.PATH_ESCAPE, "smaliPath 不允许包含 .. 逃逸：$raw")
        }
        return normalized
    }

    /**
     * 把用户提供的输出文件名清洗为安全的单段文件名，并在 [dir] 中处理重名
     * （`<base> (2).apk`、` (3).apk`）。绝不接受路径分隔符/`..`/绝对路径。
     */
    fun resolveOutputFile(dir: File, originalApkName: String, requestedName: String?): File {
        var baseName = sanitizeFileName(
            requestedName?.takeIf { it.isNotBlank() }
                ?: defaultOutputName(originalApkName)
        )
        if (!baseName.endsWith(".apk", ignoreCase = true)) {
            baseName = "$baseName.apk"
        }
        dir.mkdirs()
        var candidate = File(dir, baseName)
        if (!candidate.exists()) {
            return assertWithin(dir, candidate)
        }
        val stem = baseName.substringBeforeLast('.')
        val ext = baseName.substringAfterLast('.')
        var i = 2
        while (i < 1000) {
            val name = "$stem ($i).$ext"
            candidate = File(dir, name)
            if (!candidate.exists()) return assertWithin(dir, candidate)
            i++
        }
        throw SmaliPatchException(SmaliErrorCode.REPACK_FAILED, "输出目录重名文件过多，无法生成唯一文件名")
    }

    /** 默认输出名：`<原文件名去扩展名>-patched-debug.apk`。 */
    fun defaultOutputName(originalApkName: String): String {
        val raw = originalApkName.trim().substringAfterLast('/').substringAfterLast('\\')
        val stem = (if (raw.lowercase().endsWith(".apk")) raw.substring(0, raw.length - 4) else raw)
            .ifBlank { "app" }
        return "$stem-patched-debug.apk"
    }

    /**
     * 校验并清洗单段输出文件名。任何路径分隔、绝对路径、盘符、`..` 逃逸都直接拒绝
     * （而不是静默裁剪目录成分），控制字符与 Windows 保留字符替换为下划线。
     */
    fun sanitizeFileName(name: String): String {
        val n = name.trim()
        if (n.isEmpty() || n == "." || n == "..") {
            throw SmaliPatchException(SmaliErrorCode.PATH_ESCAPE, "非法输出文件名：$name")
        }
        if (n.contains('/') || n.contains('\\') ||
            n.startsWith("/") || Regex("^[a-zA-Z]:").containsMatchIn(n)
        ) {
            throw SmaliPatchException(
                SmaliErrorCode.PATH_ESCAPE,
                "输出文件名不允许包含路径分隔符或绝对路径：$name"
            )
        }
        if (n.contains("..")) {
            throw SmaliPatchException(SmaliErrorCode.PATH_ESCAPE, "输出文件名不允许包含 ..：$name")
        }
        if (n.any { it.isISOControl() }) {
            throw SmaliPatchException(SmaliErrorCode.PATH_ESCAPE, "输出文件名包含控制字符：$name")
        }
        // 去掉 Windows 保留字符，避免在共享/导出目录落盘失败
        return n.replace(Regex("[\\x00-\\x1f<>:\"|?*]"), "_").ifBlank { "patched.apk" }
    }
}
