package com.aicode.feature.smali.data

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.aicode.core.util.PickedUriReader
import com.aicode.feature.loghunter.data.SelfSignedCert
import com.aicode.feature.smali.domain.SmaliArtifactCleaner
import com.aicode.feature.smali.domain.SmaliArtifactStore
import com.aicode.feature.smali.domain.SmaliExporter
import com.aicode.feature.smali.domain.SmaliKeyProvider
import com.aicode.feature.smali.domain.SmaliPackageInfoReader
import com.aicode.feature.smali.domain.SmaliPathGuard
import com.aicode.feature.smali.domain.SmaliPatchException
import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliSigningKey
import com.aicode.feature.smali.domain.PackageSnapshot
import com.aicode.feature.smali.domain.SmaliInputResolver
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * content:// 与工作区/文件路径输入解析。所有本地路径都必须落在应用允许的根内，
 * 否则 [SmaliErrorCode.PATH_ESCAPE]；content 授权失败抛 [SmaliErrorCode.URI_FORBIDDEN]。
 */
@Singleton
class AndroidSmaliInputResolver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val workspaceMapper: WorkspacePathMapper
) : SmaliInputResolver {

    override fun resolve(ref: String, scratchDir: File): SmaliInputResolver.Resolved {
        val raw = ref.trim()
        if (raw.isEmpty()) {
            throw SmaliPatchException(SmaliErrorCode.APK_NOT_FOUND, "apk 参数为空")
        }

        if (raw.startsWith("content://", ignoreCase = true)) {
            val uri = Uri.parse(raw)
            val displayName = queryDisplayName(uri) ?: "input.apk"
            // 来源文件名允许携带目录成分（部分 Provider 会返回路径），取最后一段后再严格校验。
            val baseName = displayName.substringAfterLast('/').substringAfterLast('\\')
            val safeName = SmaliPathGuard.sanitizeFileName(baseName)
            val dest = File(scratchDir, "content-$safeName")
            try {
                val input = PickedUriReader.openInput(context, uri)
                    ?: throw SmaliPatchException(
                        SmaliErrorCode.URI_FORBIDDEN,
                        "无法读取 content URI（授权被拒绝或 Provider 不支持）：$raw"
                    )
                input.use { ins ->
                    dest.outputStream().use { out -> ins.copyTo(out) }
                }
            } catch (e: SmaliPatchException) {
                throw e
            } catch (sec: SecurityException) {
                throw SmaliPatchException(SmaliErrorCode.URI_FORBIDDEN, "content URI 授权被拒绝：${sec.message}")
            } catch (t: Throwable) {
                throw SmaliPatchException(SmaliErrorCode.URI_FORBIDDEN, "读取 content URI 失败：${t.message}")
            }
            if (!dest.exists() || dest.length() == 0L) {
                throw SmaliPatchException(SmaliErrorCode.APK_READ_FAILED, "content URI 复制后为空")
            }
            return SmaliInputResolver.Resolved(dest, safeName, true)
        }

        val file = resolveLocalFile(raw)
        assertAllowed(file)
        if (!file.exists()) {
            throw SmaliPatchException(SmaliErrorCode.APK_NOT_FOUND, "APK 不存在：${file.absolutePath}")
        }
        if (!file.isFile) {
            throw SmaliPatchException(SmaliErrorCode.APK_READ_FAILED, "目标不是文件：${file.absolutePath}")
        }
        return SmaliInputResolver.Resolved(file, file.name, false)
    }

    private fun resolveLocalFile(raw: String): File {
        val direct = File(raw)
        if (direct.exists()) return direct
        return try {
            workspaceMapper.resolveFile(raw)
        } catch (_: Throwable) {
            direct
        }
    }

    private fun allowedRoots(): List<File> {
        val roots = mutableListOf(
            context.filesDir,
            context.cacheDir,
            context.getExternalFilesDir(null),
            context.externalCacheDir
        )
        runCatching { workspaceMapper.resolveFile(".") }.getOrNull()?.let { roots.add(it) }
        return roots.filterNotNull().map { it.canonicalFile }
    }

    private fun assertAllowed(file: File) {
        val canonical = file.canonicalFile
        val ok = allowedRoots().any { root ->
            canonical == root || canonical.absolutePath.startsWith(root.absolutePath + File.separator)
        }
        if (!ok) {
            throw SmaliPatchException(
                SmaliErrorCode.PATH_ESCAPE,
                "拒绝访问应用工作/导出目录之外的路径：${canonical.absolutePath}"
            )
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}

/** 复用日志猎手的本机 RSA 密钥（inject_key.p12），保持签名身份与升级兼容性。 */
@Singleton
class AndroidSmaliKeyProvider @Inject constructor(
    @ApplicationContext private val context: Context
) : SmaliKeyProvider {
    override fun signingKey(): SmaliSigningKey {
        val (key, chain) = SelfSignedCert.ensure(context.filesDir)
        return SmaliSigningKey(key, chain)
    }
}

@Singleton
class AndroidPackageInfoReader @Inject constructor(
    @ApplicationContext private val context: Context
) : SmaliPackageInfoReader {
    @Suppress("DEPRECATION")
    override fun read(apk: File): PackageSnapshot? = runCatching {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: return null
        PackageSnapshot(info.packageName, info.versionName)
    }.getOrNull()
}

/**
 * 导出到用户可获取位置：
 * - API 29+：MediaStore Downloads（Download/AiCodeSmaliPatch），返回 content uri；
 * - 低版本：应用外部 Downloads 目录，并通过 FileProvider 提供分享 uri。
 */
@Singleton
class AndroidSmaliExporter @Inject constructor(
    @ApplicationContext private val context: Context
) : SmaliExporter {

    override fun export(apk: File, displayName: String): SmaliExporter.Exported? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportViaMediaStore(apk, displayName)
        } else {
            exportToExternalDownloads(apk, displayName)
        }
    }

    private fun exportViaMediaStore(apk: File, displayName: String): SmaliExporter.Exported? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/AiCodeSmaliPatch")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out ->
                apk.inputStream().use { it.copyTo(out) }
            } ?: return null
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return SmaliExporter.Exported(null, uri.toString())
    }

    private fun exportToExternalDownloads(apk: File, displayName: String): SmaliExporter.Exported? {
        val dir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            "AiCodeSmaliPatch"
        ).apply { mkdirs() }
        var target = File(dir, displayName)
        if (target.exists()) {
            val stem = displayName.removeSuffix(".apk")
            var i = 2
            while (File(dir, "$stem ($i).apk").exists()) i++
            target = File(dir, "$stem ($i).apk")
        }
        apk.inputStream().use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", target
        )
        return SmaliExporter.Exported(target.absolutePath, uri.toString())
    }
}

@Singleton
class AndroidSmaliArtifactCleaner @Inject constructor(
    @ApplicationContext private val context: Context
) : SmaliArtifactCleaner {
    private val store = SmaliArtifactStore(File(context.filesDir, "smali-patch"))
    override fun prune(keepDays: Int): Int = store.prune(keepDays)
    override fun clearHash(inputSha256: String): Boolean = store.clearHash(inputSha256)
}
