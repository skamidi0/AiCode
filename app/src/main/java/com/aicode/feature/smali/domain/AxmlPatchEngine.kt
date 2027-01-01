package com.aicode.feature.smali.domain

import com.aicode.feature.smali.domain.axml.AxmlBinaryEditor
import com.aicode.feature.smali.domain.axml.AxmlDocument
import com.aicode.feature.smali.domain.axml.AxmlErrorCode
import com.aicode.feature.smali.domain.axml.AxmlTargetResolver
import com.aicode.feature.smali.domain.axml.AxmlAttribute
import com.aicode.feature.smali.domain.axml.AxmlNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** AXML 补丁编排入口（工具层注入；与一期 [SmaliPatcher] 同构）。 */
fun interface AxmlPatcher {
    suspend fun execute(request: AxmlPatchRequest): AxmlPatchOutcome
}

/**
 * 实验性二进制 AXML 字符串/属性值编辑二期引擎。
 *
 * 仅替换目标 ZIP 条目（AndroidManifest.xml 或 res/**/*.xml），随后复用一期
 * [AlignedApkPacker] 保序重打包、删除旧签名、STORED 4 字节对齐，以及
 * [SmaliApkSigner] v1/v2 签名、[SmaliExporter] 导出与 [SmaliArtifactStore] 备份。
 *
 * 任何硬失败都返回 success=false 且 outputApk/outputUri/sha256=null，不产生半截 APK。
 */
class AxmlPatchEngine(
    private val filesDir: File,
    private val inputResolver: SmaliInputResolver,
    private val keyProvider: SmaliKeyProvider,
    private val packageReader: SmaliPackageInfoReader,
    private val exporter: SmaliExporter? = null,
    private val store: SmaliArtifactStore = SmaliArtifactStore(File(filesDir, "axml-patch")),
    private val clock: () -> Long = System::currentTimeMillis
) : AxmlPatcher {

    override suspend fun execute(request: AxmlPatchRequest): AxmlPatchOutcome {
        validate(request)?.let { return it }
        val action = request.action
        val started = System.currentTimeMillis()
        val timeout = (request.timeoutMs ?: AxmlPatchRequest.DEFAULT_TIMEOUT_MS)
            .coerceIn(1_000L, AxmlPatchRequest.MAX_TIMEOUT_MS)
        val result = withTimeoutOrNull(timeout) {
            try {
                runInterruptible(Dispatchers.IO) { runBlocking(request) }
            } catch (e: InterruptedException) {
                throw kotlinx.coroutines.CancellationException("axml patch interrupted", e)
            }
        }
        return result
            ?: axmlFailure(action, AxmlErrorCode.TIMEOUT, AxmlErrorCode.suggestion(AxmlErrorCode.TIMEOUT),
                elapsedMs = System.currentTimeMillis() - started, timeout = true)
    }

    private fun validate(request: AxmlPatchRequest): AxmlPatchOutcome? {
        val action = request.action
        if (action != "inspect" && action != "patch") {
            return axmlFailure(action, AxmlErrorCode.BAD_ARGS, "action 必须是 inspect 或 patch，收到：$action")
        }
        if (request.apkPath.isBlank()) {
            return axmlFailure(action, AxmlErrorCode.BAD_ARGS, "缺少 apk 参数（路径或 content:// URI）")
        }
        if (action == "patch") {
            if (request.newValue == null) {
                return axmlFailure(
                    action, AxmlErrorCode.BAD_ARGS,
                    "patch 必须提供 newValue（允许空字符串；定位修改时可用 nodePath+attrName 等）。"
                )
            }
            val hasLocator = !request.nodePath.isNullOrBlank() ||
                !request.attrName.isNullOrBlank() || request.attrIndex != null ||
                request.textIndex != null || request.stringIndex != null
            if (!hasLocator && request.oldValue.isNullOrEmpty()) {
                return axmlFailure(
                    action, AxmlErrorCode.BAD_ARGS,
                    "patch 需要 oldValue 唯一匹配，或提供 nodePath/attrName/attrIndex/textIndex/stringIndex 定位。"
                )
            }
        }
        return null
    }

    private fun runBlocking(request: AxmlPatchRequest): AxmlPatchOutcome {
        val action = request.action
        val started = System.currentTimeMillis()
        val scratch = File(filesDir, "axml-patch/_incoming").apply { mkdirs() }

        val resolved = try {
            inputResolver.resolve(request.apkPath, scratch)
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "", e.details, started)
        }

        val sha: String
        val runDir: SmaliArtifactStore.RunDir
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val tmp = File(scratch, "copy-${System.nanoTime()}.apk")
            resolved.file.inputStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            sha = digest.digest().joinToString("") { "%02x".format(it) }
            runDir = store.createRunDir(sha, clock())
            if (!tmp.renameTo(runDir.originalApk)) {
                tmp.copyTo(runDir.originalApk, overwrite = true)
                tmp.delete()
            }
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "", e.details, started)
        } catch (t: Throwable) {
            return fail(action, AxmlErrorCode.APK_READ_FAILED, "复制/读取 APK 失败：${t.message}", started = started)
        }
        runCatching { scratch.listFiles()?.forEach { it.delete() } }

        // 目标条目作用域校验。
        val entryName = try {
            normalizeEntry(request.entry)
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "", e.details, started)
        }

        val packageInfo = runCatching { packageReader.read(runDir.originalApk) }.getOrNull()
        val warnings = ArrayList<String>()
        if (packageInfo == null) {
            warnings += "未能读取 packageName/versionName（PackageManager 不可用或解析失败），不影响 AXML 编辑。"
        }

        // 读取并解析目标条目。
        val entryBytes = try {
            readEntry(runDir.originalApk, entryName)
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "", e.details, started)
        }
        val doc = try {
            AxmlDocument.parse(entryName, entryBytes)
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "", e.details, started)
        }

        return if (action == "inspect") {
            runInspect(request, runDir, entryName, doc, warnings, started)
        } else {
            runPatch(request, runDir, entryName, entryBytes, doc, sha, warnings, started)
        }
    }

    private fun runInspect(
        request: AxmlPatchRequest,
        runDir: SmaliArtifactStore.RunDir,
        entryName: String,
        doc: AxmlDocument,
        warnings: MutableList<String>,
        started: Long
    ): AxmlPatchOutcome {
        val limit = request.limit?.coerceIn(1, AxmlPatchRequest.MAX_LIMIT) ?: AxmlPatchRequest.DEFAULT_LIMIT
        val offset = request.offset?.coerceAtLeast(0) ?: 0
        val page = doc.nodes.drop(offset).take(limit)
        val truncated = offset + page.size < doc.nodes.size

        val entries = listInspectableEntries(runDir.originalApk)
        val inspect = AxmlInspectResult(
            entry = entryName,
            entries = entries,
            stringCount = doc.stringCount,
            utf8 = doc.pool.utf8,
            totalNodes = doc.nodes.size,
            limit = limit,
            offset = offset,
            nodes = page.map { it.toView() },
            truncated = truncated
        )
        return AxmlPatchOutcome(
            action = "inspect",
            success = true,
            message = "inspect 完成：共 ${doc.nodes.size} 个节点、${doc.stringCount} 条字符串。",
            entry = entryName,
            elapsedMs = System.currentTimeMillis() - started,
            inspect = inspect,
            warnings = warnings
        )
    }

    private fun runPatch(
        request: AxmlPatchRequest,
        runDir: SmaliArtifactStore.RunDir,
        entryName: String,
        originalEntryBytes: ByteArray,
        doc: AxmlDocument,
        sha: String,
        warnings: MutableList<String>,
        started: Long
    ): AxmlPatchOutcome {
        val target = try {
            AxmlTargetResolver.resolve(doc, request)
        } catch (e: SmaliPatchException) {
            return fail("patch", e.code, e.message ?: "", e.details, started)
        }
        warnings += target.warnings

        // 二进制手术 + 重新解析自检（保证产出是合法 AXML 且目标值已更新）。
        val patchedBytes = try {
            val bytes = AxmlBinaryEditor.replaceString(doc, target.stringIndex, request.newValue!!)
            val reparsed = AxmlDocument.parse(entryName, bytes)
            val now = reparsed.pool.strings.getOrNull(target.stringIndex)
            if (now != request.newValue) {
                throw SmaliPatchException(
                    AxmlErrorCode.AXML_CORRUPT,
                    "重编码后字符串索引 ${target.stringIndex} 的值与预期不一致。"
                )
            }
            bytes
        } catch (e: SmaliPatchException) {
            return fail("patch", e.code, e.message ?: "", e.details, started)
        }

        // 仅替换目标 ZIP 条目，保序重打包 + 删旧签名 + 4 字节对齐。
        val unsignedApk = File(runDir.work, "unsigned-aligned.apk")
        val packResult = try {
            AlignedApkPacker.pack(
                runDir.originalApk,
                unsignedApk,
                mapOf(entryName to patchedBytes)
            )
        } catch (e: SmaliPatchException) {
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "", e.details, started)
        } catch (t: Throwable) {
            cleanupWork(runDir)
            return fail("patch", AxmlErrorCode.REPACK_FAILED, "重打包异常：${t.message}", started = started)
        }
        if (packResult.changedEntries != listOf(entryName)) {
            cleanupWork(runDir)
            return fail(
                "patch", AxmlErrorCode.REPACK_FAILED,
                "重打包替换条目异常：${packResult.changedEntries}", started = started
            )
        }
        val misaligned = runCatching {
            ZipAlignmentInspector.inspect(unsignedApk)
                .filter { it.method == java.util.zip.ZipEntry.STORED && !it.aligned4 }
                .map { it.name }
        }.getOrDefault(emptyList())
        if (misaligned.isNotEmpty()) {
            cleanupWork(runDir)
            return fail(
                "patch", AxmlErrorCode.ALIGN_FAILED,
                "以下 STORED 条目未完成 4 字节对齐：${misaligned.joinToString(", ")}", started = started
            )
        }

        // 输出命名（AXML 专用后缀，避免与 smali 产物混淆），签名 + 自检。
        val outputName = axmlOutputName(runDir.originalApk.name, request.outputName)
        val finalApk = try {
            SmaliPathGuard.resolveOutputFile(runDir.out, runDir.originalApk.name, outputName)
        } catch (e: SmaliPatchException) {
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "", e.details, started)
        }
        try {
            val key = keyProvider.signingKey()
            SmaliApkSigner.sign(unsignedApk, finalApk, key.key, key.chain)
            SmaliApkSigner.verifyOrThrow(finalApk)
        } catch (e: SmaliPatchException) {
            finalApk.delete()
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "", e.details, started)
        }

        val outputSha = sha256File(finalApk)

        var outputUri: String? = null
        var userFacingPath: String? = null
        var exportWarning: String? = null
        if (exporter != null) {
            try {
                val exported = exporter.export(finalApk, outputName)
                outputUri = exported?.uri
                userFacingPath = exported?.path
            } catch (t: Throwable) {
                exportWarning = "导出到公共目录失败（${t.message}）；应用内产物仍可通过 FileProvider 分享。"
                warnings += exportWarning
            }
        }
        val outputApk = userFacingPath?.let { File(it) } ?: finalApk

        cleanupWork(runDir)

        val message = if (exportWarning != null) {
            "AXML 值已修改、签名生成，但公共目录导出失败，可使用分享功能导出。"
        } else {
            "AXML 字符串值已修改并重编码，APK 已对齐并通过 apksig 签名校验（v2 生效，并生成 v1 兼容签名块）。"
        }
        return AxmlPatchOutcome(
            action = "patch",
            success = true,
            message = message,
            apkPath = runDir.originalApk.absolutePath,
            outputApk = outputApk.absolutePath,
            outputUri = outputUri,
            sha256 = outputSha,
            entry = entryName,
            nodePath = target.slot.nodePath,
            stringIndex = target.stringIndex,
            replacedSlots = target.sharedUsageCount,
            sharedStringIndex = target.sharedUsageCount > 1,
            originalSize = runDir.originalApk.length(),
            patchedSize = patchedBytes.size.toLong(),
            outputSize = finalApk.length(),
            outputBackup = runDir.originalApk.absolutePath,
            elapsedMs = System.currentTimeMillis() - started,
            warnings = warnings
        )
    }

    /** 校验/规范化目标 ZIP 内条目名；默认 AndroidManifest.xml，允许 res/**/*.xml。 */
    internal fun normalizeEntry(raw: String?): String {
        val e = raw?.trim().orEmpty()
        if (e.isEmpty()) return "AndroidManifest.xml"
        if (e.contains('\\') || e.startsWith("/") || Regex("^[a-zA-Z]:.*").matches(e)) {
            throw SmaliPatchException(
                AxmlErrorCode.PATH_ESCAPE,
                "条目名不允许绝对路径、反斜杠或盘符：$e",
                mapOf("entry" to e)
            )
        }
        val segments = e.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) {
            throw SmaliPatchException(
                AxmlErrorCode.PATH_ESCAPE,
                "条目名不允许包含 .. 路径逃逸：$e",
                mapOf("entry" to e)
            )
        }
        val normalized = segments.joinToString("/")

        if (normalized == "resources.arsc" || normalized.endsWith("/resources.arsc")) {
            throw SmaliPatchException(
                AxmlErrorCode.NOT_SUPPORTED,
                "resources.arsc 不支持编辑：本期仅允许修改二进制 XML 字符串池中的已有值，" +
                    "不能改资源表、资源 ID、主题引用或资源重映射。",
                mapOf("entry" to normalized, "reason" to "resources_arsc")
            )
        }
        if (normalized == "AndroidManifest.xml") return normalized
        val isResXml = normalized.startsWith("res/") &&
            normalized.lowercase().endsWith(".xml") &&
            !normalized.endsWith("/")
        if (!isResXml) {
            throw SmaliPatchException(
                AxmlErrorCode.AXML_ENTRY_UNSUPPORTED,
                "仅支持根目录 AndroidManifest.xml 或 res/**/*.xml 二进制条目；" +
                    "当前条目 $normalized 不在支持范围（不支持 resources.arsc、图片/so/dex 等非 XML 资源）。",
                mapOf("entry" to normalized, "reason" to "unsupported_entry")
            )
        }
        return normalized
    }

    private fun readEntry(apk: File, name: String): ByteArray {
        ZipFile(apk).use { zf ->
            val entry = zf.getEntry(name)
                ?: throw SmaliPatchException(
                    AxmlErrorCode.AXML_ENTRY_NOT_FOUND,
                    "APK 中不存在条目 $name。请用 inspect 查看可用的 AndroidManifest.xml / res/**/*.xml。",
                    mapOf("entry" to name)
                )
            return zf.getInputStream(entry).use { it.readBytes() }
        }
    }

    private fun listInspectableEntries(apk: File): List<AxmlEntryView> {
        ZipFile(apk).use { zf ->
            return zf.entries().asSequence()
                .filter { !it.isDirectory }
                .map { it.name }
                .filter { it == "AndroidManifest.xml" ||
                    (it.startsWith("res/") && it.lowercase().endsWith(".xml")) }
                .sorted()
                .map { name ->
                    val bytes = zf.getInputStream(zf.getEntry(name)).use { it.readBytes() }
                    val binary = isBinaryAxml(bytes)
                    var count: Int? = null
                    var utf8: Boolean? = null
                    if (binary) {
                        runCatching {
                            val pool = com.aicode.feature.smali.domain.axml.AxmlStringPool.parse(bytes, 8)
                            count = pool.stringCount
                            utf8 = pool.utf8
                        }
                    }
                    AxmlEntryView(
                        name = name,
                        size = bytes.size.toLong(),
                        stringCount = count,
                        utf8 = utf8,
                        binary = binary
                    )
                }
                .toList()
        }
    }

    private fun isBinaryAxml(bytes: ByteArray): Boolean =
        bytes.size >= 8 &&
            (bytes[0].toInt() and 0xff) == 0x03 &&
            (bytes[1].toInt() and 0xff) == 0x00 &&
            (bytes[2].toInt() and 0xff) == 0x08 &&
            (bytes[3].toInt() and 0xff) == 0x00

    private fun axmlOutputName(originalName: String, requested: String?): String {
        val raw = requested?.takeIf { it.isNotBlank() }
        if (raw != null) {
            val cleaned = SmaliPathGuard.sanitizeFileName(raw)
            return if (cleaned.lowercase().endsWith(".apk")) cleaned else "$cleaned.apk"
        }
        val rawStem = originalName.trim().substringAfterLast('/').substringAfterLast('\\')
        val stem = (if (rawStem.lowercase().endsWith(".apk")) rawStem.dropLast(4) else rawStem)
            .ifBlank { "app" }
        return SmaliPathGuard.sanitizeFileName("$stem-axml-debug.apk")
    }

    private fun cleanupWork(runDir: SmaliArtifactStore.RunDir) {
        runCatching { runDir.work.deleteRecursively() }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fail(
        action: String,
        code: String,
        message: String,
        details: Map<String, String> = emptyMap(),
        started: Long
    ): AxmlPatchOutcome {
        val full = if (details.isEmpty()) message else
            "$message（${details.entries.joinToString(", ") { "${it.key}=${it.value}" }}）"
        return axmlFailure(
            action, code, full.ifBlank { AxmlErrorCode.suggestion(code) },
            details = details, elapsedMs = System.currentTimeMillis() - started
        )
    }

    private fun AxmlNode.toView(): AxmlNodeView = AxmlNodeView(
        nodeIndex = nodeIndex,
        path = path,
        tag = tag,
        depth = depth,
        namespace = namespaceUri,
        attributes = attributes.map { it.toView() },
        texts = texts.map {
            AxmlTextView(
                textIndex = it.textIndex,
                value = it.value,
                stringIndex = it.stringIndex,
                editable = it.editable
            )
        }
    )

    private fun AxmlAttribute.toView(): AxmlAttributeView = AxmlAttributeView(
        attrIndex = attrIndex,
        name = name,
        prefix = prefix,
        namespace = namespaceUri,
        value = rawValue,
        stringIndex = stringIndex,
        valueType = valueType,
        valueTypeName = valueTypeName(valueType),
        editable = editable,
        blockedReason = blockedReason
    )

    private fun valueTypeName(type: Int): String = when (type) {
        0x01 -> "reference"
        0x03 -> "string"
        0x10 -> "int_dec"
        0x11 -> "int_hex"
        0x12 -> "boolean"
        else -> "type_0x${"%02x".format(type)}"
    }
}
