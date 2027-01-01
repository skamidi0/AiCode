package com.aicode.feature.smali.domain

import java.io.File
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * 引擎与 Android 框架之间的隔离接口。纯 JVM 单测注入 fake；
 * 生产实现位于 `feature.smali.data`（Context / ContentResolver / PackageManager / MediaStore）。
 */

/** 补丁编排入口（便于工具层注入与单测伪造）。 */
fun interface SmaliPatcher {
    suspend fun execute(request: SmaliPatchRequest): SmaliPatchOutcome
}

/** 把用户给的 APK 引用（content://、工作区路径、绝对路径）解析为私有工作目录内的本地文件。 */
fun interface SmaliInputResolver {
    data class Resolved(
        val file: File,
        val displayName: String,
        val isContentUri: Boolean
    )

    /**
     * @param scratchDir 引擎提供的一次性暂存目录（位于 filesDir 内），content:// 复制到这里
     * @throws SmaliPatchException PATH_ESCAPE / URI_FORBIDDEN / APK_NOT_FOUND / APK_READ_FAILED
     */
    fun resolve(ref: String, scratchDir: File): Resolved
}

/** 签名密钥供给；生产侧复用 [com.aicode.feature.loghunter.data.SelfSignedCert]。 */
fun interface SmaliKeyProvider {
    fun signingKey(): SmaliSigningKey
}

data class SmaliSigningKey(
    val key: PrivateKey,
    val chain: List<X509Certificate>
)

/** 包名/版本读取；Android 侧用 PackageManager.getPackageArchiveInfo，失败返回 null。 */
fun interface SmaliPackageInfoReader {
    fun read(apk: File): PackageSnapshot?
}

data class PackageSnapshot(
    val packageName: String?,
    val versionName: String?
)

/** 导出到用户可获取位置（Downloads / 公共目录）并返回可分享的 content uri。 */
fun interface SmaliExporter {
    data class Exported(
        val path: String?,
        val uri: String?
    )

    /** 把 [apk] 以 [displayName] 导出；无法导出时抛异常或返回 null（引擎降级为仅应用内产物）。 */
    fun export(apk: File, displayName: String): Exported?
}

/** 按输入 hash 清理历史产物（LRU/显式清理）。 */
interface SmaliArtifactCleaner {
    /** 清理超过 [keepDays] 的产物目录；返回删除的目录数。 */
    fun prune(keepDays: Int = 7): Int

    /** 显式清理某个目标 hash 的全部时间戳产物与备份。 */
    fun clearHash(inputSha256: String): Boolean
}
