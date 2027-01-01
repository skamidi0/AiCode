package com.aicode.feature.smali.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * smali 文本补丁一期端到端编排器（纯 JVM + 可注入 Android 服务）。
 *
 * 成功路径返回 [SmaliPatchOutcome.ok]=true 且带真实产物；任何硬失败返回
 * ok=false / errorCode 且 outputApk 为 null。业务失败由工具层映射为
 * [com.aicode.feature.agent.domain.tool.ToolResult.Error]，避免被副作用台账误记为成功。
 */
class SmaliPatchEngine(
    private val filesDir: File,
    private val inputResolver: SmaliInputResolver,
    private val keyProvider: SmaliKeyProvider,
    private val packageReader: SmaliPackageInfoReader,
    private val exporter: SmaliExporter? = null,
    private val store: SmaliArtifactStore = SmaliArtifactStore(File(filesDir, "smali-patch")),
    private val clock: () -> Long = System::currentTimeMillis
) : SmaliPatcher {

    override suspend fun execute(request: SmaliPatchRequest): SmaliPatchOutcome {
        validate(request)?.let { return it }
        val action = request.action
        val timeout = request.timeoutMs.coerceIn(
            1_000L, SmaliPatchRequest.MAX_TIMEOUT_MS
        )
        val result = withTimeoutOrNull(timeout) {
            // runInterruptible 会在父协程超时/取消时中断阻塞线程；仅 withContext(IO)
            // 无法打断 CountDownLatch/外部进程等待，取消测试会一直挂到 CI 超时。
            try {
                runInterruptible(Dispatchers.IO) { runBlocking(request) }
            } catch (e: InterruptedException) {
                throw kotlinx.coroutines.CancellationException("smali patch interrupted", e)
            }
        }
        // 超时返回 TIMEOUT；父协程取消时 CancellationException 自然向上传播，
        // 由工具边界映射为错误码 CANCELLED（避免吞掉结构化取消信号）。
        return result ?: SmaliPatchOutcome.cancelled(action, timeout = true)
    }

    private fun validate(request: SmaliPatchRequest): SmaliPatchOutcome? {
        val action = request.action
        if (action != "inspect" && action != "patch") {
            return fail(action, SmaliErrorCode.BAD_ARGS, "action 必须是 inspect 或 patch，收到：$action")
        }
        if (request.apk.isBlank()) {
            return fail(action, SmaliErrorCode.BAD_ARGS, "缺少 apk 参数（路径或 content:// URI）")
        }
        if (request.className.isNullOrBlank() && request.smaliPath.isNullOrBlank()) {
            return fail(action, SmaliErrorCode.BAD_ARGS, "className 与 smaliPath 必须提供其中之一")
        }
        if (!request.className.isNullOrBlank() && !request.smaliPath.isNullOrBlank()) {
            return fail(action, SmaliErrorCode.BAD_ARGS, "className 与 smaliPath 二选一，不要同时提供")
        }
        if (action == "patch") {
            val textMode = !request.oldText.isNullOrEmpty() && !request.newText.isNullOrEmpty()
            val methodMode = !request.methodName.isNullOrBlank() && !request.newText.isNullOrEmpty()
            if (!textMode && !methodMode) {
                return fail(
                    action, SmaliErrorCode.BAD_ARGS,
                    "补丁需要二选一：① oldText+newText 文本替换；② methodName(+methodSignature)+newText 方法替换"
                )
            }
            if (!request.oldText.isNullOrEmpty() && request.newText.isNullOrEmpty()) {
                return fail(action, SmaliErrorCode.BAD_ARGS, "文本替换模式必须同时提供 oldText 与 newText")
            }
            if (!request.oldText.isNullOrEmpty() && !request.methodName.isNullOrBlank()) {
                return fail(
                    action, SmaliErrorCode.BAD_ARGS,
                    "文本替换（oldText+newText）与方法替换（methodName+newText）互斥，请只选择一种"
                )
            }
        }
        return null
    }

    private fun runBlocking(request: SmaliPatchRequest): SmaliPatchOutcome {
        val action = request.action
        val scratch = File(filesDir, "smali-patch/_incoming").apply { mkdirs() }
        val resolved = try {
            inputResolver.resolve(request.apk, scratch)
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "")
        }

        // 流式复制到临时文件并计算 SHA-256，再落入按 hash 组织的备份目录。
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
                    out.flush()
                }
            }
            sha = digest.digest().joinToString("") { "%02x".format(it) }
            runDir = store.createRunDir(sha, clock())
            if (!tmp.renameTo(runDir.originalApk)) {
                tmp.copyTo(runDir.originalApk, overwrite = true)
                tmp.delete()
            }
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "")
        } catch (t: Throwable) {
            return fail(action, SmaliErrorCode.APK_READ_FAILED, "复制/读取 APK 失败：${t.message}")
        }
        // 清理 content:// 复制产生的暂存文件（备份已落盘）。
        runCatching { scratch.listFiles()?.forEach { it.delete() } }

        // 输入类型检测（AAB/cdex/split/损坏）。
        try {
            ApkInputDetector.detect(runDir.originalApk)
        } catch (e: SmaliPatchException) {
            return fail(action, e.code, e.message ?: "")
        }

        val packageInfo = runCatching { packageReader.read(runDir.originalApk) }.getOrNull()
        val warnings = ArrayList<String>()
        if (packageInfo == null) {
            warnings += "未能读取 packageName/versionName（PackageManager 不可用或解析失败），已置空，不影响补丁。"
        }

        // 解压全部 dex 到工作目录，供定位/反汇编。
        val dexDir = File(runDir.work, "dex")
        dexDir.mkdirs()
        val dexEntries = extractDexes(runDir.originalApk, dexDir)
        if (dexEntries.isEmpty()) {
            return fail(action, SmaliErrorCode.APK_READ_FAILED, "APK 中没有可处理的 classes*.dex")
        }

        val type = SmaliTypeNames.normalize(request.className, request.smaliPath)
        val match = SmaliDexRoundtrip.locateClass(dexEntries, type)
            ?: return fail(action, SmaliErrorCode.CLASS_NOT_FOUND, "未在任何 dex 中找到类 $type")

        return if (action == "inspect") {
            runInspect(request, runDir, match, type, packageInfo, warnings)
        } else {
            runPatch(request, runDir, match, type, packageInfo, warnings, sha)
        }
    }

    private fun extractDexes(apk: File, outDir: File): List<File> {
        val result = ArrayList<File>()
        ZipFile(apk).use { zf ->
            zf.entries().asSequence()
                .filter { !it.isDirectory && it.name.matches(Regex("classes(\\d+)?\\.dex", RegexOption.IGNORE_CASE)) && !it.name.contains('/') }
                .forEach { entry ->
                    val target = File(outDir, entry.name)
                    zf.getInputStream(entry).use { input ->
                        target.outputStream().use { input.copyTo(it) }
                    }
                    result.add(target)
                }
        }
        return result.sortedWith(compareBy({ SmaliDexRoundtrip.dexNumber(it.name) }, { it.name }))
    }

    private fun runInspect(
        request: SmaliPatchRequest,
        runDir: SmaliArtifactStore.RunDir,
        match: SmaliDexRoundtrip.DexMatch,
        type: String,
        packageInfo: PackageSnapshot?,
        warnings: MutableList<String>
    ): SmaliPatchOutcome {
        val limit = request.limit.coerceIn(1, SmaliPatchRequest.MAX_LIMIT)
        val offset = request.offset.coerceAtLeast(0)
        val (total, page) = SmaliDexRoundtrip.listMethods(match.dexFile, type, limit, offset)

        var snippet: String? = null
        var snippetMethod: String? = null
        var snippetSignature: String? = null
        if (!request.methodName.isNullOrBlank()) {
            try {
                val inspectDir = File(runDir.work, "inspect").apply { mkdirs() }
                SmaliDexRoundtrip.disassemble(
                    match.dexFile, inspectDir,
                    SmaliDexRoundtrip.inferApiLevel(match.dexFile),
                    classFilter = listOf(type)
                )
                val smaliFile = File(inspectDir, match.smaliRelativePath)
                if (!smaliFile.exists()) {
                    warnings += "反汇编产物中未找到 $type 的 smali 文件，无法返回方法片段。"
                } else {
                    val text = smaliFile.readText(Charsets.UTF_8)
                    val block = SmaliTextEditor.selectBlock(
                        text, request.methodName, request.methodSignature, type
                    )
                    snippet = text.substring(block.start, block.end + 1)
                    snippetMethod = block.name
                    snippetSignature = block.signature
                }
            } catch (e: SmaliPatchException) {
                warnings += "方法片段提取失败（${e.code}：${e.message}）；方法列表仍可使用。"
            }
        }

        val inspect = SmaliInspectResult(
            dexName = match.dexFile.name,
            className = type,
            smaliPath = match.smaliRelativePath,
            total = total,
            limit = limit,
            offset = offset,
            methods = page,
            snippet = snippet,
            snippetMethod = snippetMethod,
            snippetSignature = snippetSignature
        )
        return SmaliPatchOutcome.inspect("inspect", inspect, warnings)
            .copy(packageName = packageInfo?.packageName, versionName = packageInfo?.versionName)
    }

    private fun runPatch(
        request: SmaliPatchRequest,
        runDir: SmaliArtifactStore.RunDir,
        match: SmaliDexRoundtrip.DexMatch,
        type: String,
        packageInfo: PackageSnapshot?,
        warnings: MutableList<String>,
        sha: String
    ): SmaliPatchOutcome {
        val dexEntryName = match.dexFile.name
        val patchMeta = LinkedHashMap<String, String>()
        patchMeta["inputSha256"] = sha
        patchMeta["dex"] = dexEntryName
        patchMeta["smaliPath"] = match.smaliRelativePath

        // 1) 反汇编整个目标 dex（回写需要全部类）。
        val smaliDir = File(runDir.work, "smali").apply { mkdirs() }
        try {
            SmaliDexRoundtrip.disassemble(
                match.dexFile, smaliDir, SmaliDexRoundtrip.inferApiLevel(match.dexFile)
            )
        } catch (e: SmaliPatchException) {
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "")
        }
        val smaliFile = File(smaliDir, match.smaliRelativePath)
        if (!smaliFile.exists()) {
            cleanupWork(runDir)
            return fail("patch", SmaliErrorCode.CLASS_NOT_FOUND, "反汇编后未找到 $type 的 smali 文件")
        }

        // 2) 文本/方法修改。
        val originalText = smaliFile.readText(Charsets.UTF_8)
        val updatedText = try {
            if (!request.oldText.isNullOrEmpty()) {
                SmaliTextEditor.replaceUnique(
                    originalText, request.oldText, request.newText.orEmpty(), type
                )
            } else {
                val (updated, block) = SmaliTextEditor.replaceMethod(
                    originalText,
                    request.methodName,
                    request.methodSignature,
                    request.newText.orEmpty(),
                    type
                )
                patchMeta["method"] = block.name
                patchMeta["methodSignature"] = block.signature
                updated
            }
        } catch (e: SmaliPatchException) {
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "", details = e.details)
        }
        smaliFile.writeText(updatedText, Charsets.UTF_8)

        // 3) 汇编 + dex 校验。
        val assembledDir = File(runDir.work, "assembled").apply { mkdirs() }
        val newDex = File(assembledDir, dexEntryName)
        try {
            val allSmali = SmaliDexRoundtrip.collectSmaliFiles(smaliDir)
            if (allSmali.isEmpty()) {
                throw SmaliPatchException(SmaliErrorCode.ASSEMBLE_FAILED, "反汇编目录没有 smali 文件")
            }
            SmaliDexRoundtrip.assemble(
                allSmali, newDex, SmaliDexRoundtrip.inferApiLevel(match.dexFile)
            )
            SmaliDexRoundtrip.verifyDex(newDex)
        } catch (e: SmaliPatchException) {
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "", details = e.details)
        }
        patchMeta["assembledDexBytes"] = newDex.length().toString()

        // 4) 对齐重打包（未签名）。
        val unsignedApk = File(runDir.work, "unsigned-aligned.apk")
        val packResult = try {
            AlignedApkPacker.pack(
                runDir.originalApk,
                unsignedApk,
                mapOf(dexEntryName to newDex.readBytes())
            )
        } catch (e: SmaliPatchException) {
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "")
        } catch (t: Throwable) {
            cleanupWork(runDir)
            return fail("patch", SmaliErrorCode.REPACK_FAILED, "重打包异常：${t.message}")
        }
        // 对齐自检：所有 STORED 条目数据偏移必须 4 字节对齐。
        val misaligned = runCatching {
            ZipAlignmentInspector.inspect(unsignedApk)
                .filter { it.method == java.util.zip.ZipEntry.STORED && !it.aligned4 }
                .map { it.name }
        }.getOrDefault(emptyList())
        if (misaligned.isNotEmpty()) {
            cleanupWork(runDir)
            return fail(
                "patch", SmaliErrorCode.ALIGN_FAILED,
                "以下 STORED 条目未完成 4 字节对齐：${misaligned.joinToString(", ")}"
            )
        }
        patchMeta["alignedStoredEntries"] = packResult.alignedStoredEntries.toString()
        patchMeta["removedSignatureEntries"] = packResult.removedSignatureEntries.size.toString()

        // 5) 签名 + 自检。
        val outputName = normalizeOutputName(runDir.originalApk.name, request.outputName)
        val finalApk = try {
            SmaliPathGuard.resolveOutputFile(runDir.out, runDir.originalApk.name, request.outputName)
        } catch (e: SmaliPatchException) {
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "")
        }
        try {
            val key = keyProvider.signingKey()
            SmaliApkSigner.sign(unsignedApk, finalApk, key.key, key.chain)
            SmaliApkSigner.verifyOrThrow(finalApk)
        } catch (e: SmaliPatchException) {
            finalApk.delete()
            cleanupWork(runDir)
            return fail("patch", e.code, e.message ?: "")
        }

        val sha256 = sha256File(finalApk)
        patchMeta["outputBytes"] = finalApk.length().toString()

        // 6) 导出到公共目录（最佳努力；失败不摧毁已签名产物）。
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
                patchMeta["exportErrorCode"] = SmaliErrorCode.EXPORT_FAILED
            }
        }
        val outputApk = userFacingPath?.let { File(it) } ?: finalApk

        // 成功后清理临时反汇编/汇编/未签名文件，保留 original.apk 备份与最终产物。
        cleanupWork(runDir)

        val message = if (exportWarning != null) {
            "补丁 APK 已签名生成，但公共目录导出失败，可使用分享功能导出。"
        } else {
            "补丁 APK 已生成、对齐并通过 v1/v2 签名校验。"
        }
        return SmaliPatchOutcome.success(
            action = "patch",
            outputApk = outputApk,
            outputUri = outputUri,
            sha256 = sha256,
            packageName = packageInfo?.packageName,
            versionName = packageInfo?.versionName,
            changedFiles = listOf(dexEntryName),
            warnings = warnings,
            message = message,
            patchMeta = patchMeta
        )
    }

    private fun normalizeOutputName(originalName: String, requested: String?): String {
        val base = SmaliPathGuard.sanitizeFileName(
            requested?.takeIf { it.isNotBlank() } ?: SmaliPathGuard.defaultOutputName(originalName)
        )
        return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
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
        details: Map<String, String> = emptyMap()
    ): SmaliPatchOutcome {
        val full = if (details.isEmpty()) message else "$message（${
            details.entries.joinToString(", ") { "${it.key}=${it.value}" }
        }）"
        return SmaliPatchOutcome.failed(
            action = action,
            code = code,
            message = full.ifBlank { SmaliErrorCode.suggestion(code) }
        )
    }
}
