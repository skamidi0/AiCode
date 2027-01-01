package com.aicode.feature.smali.domain

import java.io.File
import java.util.zip.ZipFile

/**
 * 输入 APK 静态检测：把一期明确不支持的输入以 [SmaliErrorCode.UNSUPPORTED_INPUT] /
 * [SmaliErrorCode.APK_READ_FAILED] 拒绝，并给出中文建议，而不是伪成功。
 *
 * 检测项：
 * - 不存在 / 空文件 / 非 ZIP 魔数 / ZIP 损坏；
 * - AAB（.aab 后缀、`base/manifest/AndroidManifest.xml`、`BundleConfig.pb`）；
 * - compact dex（`cdex` 魔数、`.cdex` 条目）；
 * - split 特征（AndroidManifest 中 vending splits 元数据 / split 标记）。
 */
object ApkInputDetector {

    enum class Kind { ZIP_APK, AAB, SPLIT, CDEX, NON_ZIP, CORRUPT }

    data class Info(
        val kind: Kind,
        val dexEntries: List<String>,
        val entryNames: List<String>
    )

    private const val ZIP_LOCAL_HEADER = 0x04034b50
    private const val ZIP_EOCD = 0x06054b50
    private const val CDEX_MAGIC = "cdex"

    fun detect(file: File): Info {
        if (!file.exists()) {
            throw SmaliPatchException(SmaliErrorCode.APK_NOT_FOUND, "APK 不存在：${file.absolutePath}")
        }
        if (file.length() == 0L) {
            throw SmaliPatchException(SmaliErrorCode.APK_READ_FAILED, "APK 文件为空：${file.name}")
        }

        // 魔数快速判断（ZIP local header / EOCD）。
        file.inputStream().use { input ->
            val head = ByteArray(4)
            if (input.read(head) < 4 || !isZipMagic(head)) {
                // 不是 ZIP：可能是 cdex（单 dex 被改后缀）或其它格式。
                val magic = String(head, Charsets.US_ASCII)
                if (magic.startsWith(CDEX_MAGIC)) {
                    throw unsupported("检测到 compact dex（cdex）魔数，一期不支持 compact dex 回写，请先转换为标准 dex 或使用容器后端。")
                }
                throw SmaliPatchException(
                    SmaliErrorCode.APK_READ_FAILED,
                    "文件不是有效的 ZIP/APK（魔数 ${magic.toCharArray().joinToString(" ") { "%02x".format(it.code) }}），可能已损坏或并非 APK。"
                )
            }
        }

        val entries: List<String> = try {
            ZipFile(file).use { zf -> zf.entries().asSequence().map { it.name }.toList() }
        } catch (t: Throwable) {
            throw SmaliPatchException(
                SmaliErrorCode.APK_READ_FAILED,
                "无法打开 ZIP/APK（${t.javaClass.simpleName}: ${t.message}），文件可能已损坏。"
            )
        }

        val lower = entries.map { it.lowercase() }
        val name = file.name.lowercase()

        // AAB：后缀或 bundle 结构。
        if (name.endsWith(".aab") ||
            lower.any { it == "bundleconfig.pb" || it.startsWith("base/manifest/") }
        ) {
            throw unsupported("检测到 Android App Bundle（.aab）。一期仅支持单 APK；AAB 需先经 bundletool 转成通用 APK，或使用规划中的容器 CLI 后端。")
        }

        // compact dex 条目（部分加固/新构建会把 dex 存为 cdex）。
        if (lower.any { it.endsWith(".cdex") }) {
            throw unsupported("检测到 compact dex（.cdex）条目。一期仅支持标准 dex 文本补丁与回写，请先转换或使用容器后端。")
        }
        ZipFile(file).use { zf ->
            zf.entries().asSequence()
                .filter { it.name.endsWith(".dex") && !it.isDirectory }
                .firstOrNull { entry ->
                    runCatching {
                        zf.getInputStream(entry).use { ins ->
                            val b = ByteArray(4)
                            ins.read(b) == 4 && String(b, Charsets.US_ASCII).startsWith(CDEX_MAGIC)
                        }
                    }.getOrDefault(false)
                }
                ?.let {
                    throw unsupported("dex 条目 ${it.name} 是 compact dex（cdex 魔数），一期不支持直接补丁。")
                }
        }

        // split：扫描二进制 AndroidManifest 的 UTF-16/ASCII 标记。
        val manifest = entries.firstOrNull { it.equals("AndroidManifest.xml", ignoreCase = true) }
        if (manifest != null && looksLikeSplitManifest(file, manifest)) {
            throw unsupported(
                "检测到 split APK 特征（AndroidManifest 含 com.android.vending.splits / split 标记）。" +
                    "一期仅处理单个 base APK，不支持 split 合并；请选择 base APK，并确认目标类不依赖其它 split 中的代码/资源。"
            )
        }

        val dex = entries.filter {
            it.matches(Regex("classes(\\d+)?\\.dex", RegexOption.IGNORE_CASE)) &&
                !it.contains('/')
        }.sorted()
        if (dex.isEmpty()) {
            throw SmaliPatchException(
                SmaliErrorCode.APK_READ_FAILED,
                "APK 中没有找到 classes*.dex 条目，可能是纯资源包或损坏文件。"
            )
        }
        return Info(Kind.ZIP_APK, dex, entries)
    }

    private fun isZipMagic(b: ByteArray): Boolean {
        val v = ((b[0].toInt() and 0xff) shl 0) or
            ((b[1].toInt() and 0xff) shl 8) or
            ((b[2].toInt() and 0xff) shl 16) or
            ((b[3].toInt() and 0xff) shl 24)
        return v == ZIP_LOCAL_HEADER || v == ZIP_EOCD
    }

    private fun looksLikeSplitManifest(file: File, manifestName: String): Boolean = runCatching {
        ZipFile(file).use { zf ->
            val entry = zf.getEntry(manifestName) ?: return@use false
            zf.getInputStream(entry).use { input ->
                val bytes = input.readNBytes(MAX_MANIFEST_BYTES)
                val ascii = String(bytes, Charsets.ISO_8859_1)
                val utf16 = String(bytes, Charsets.UTF_16LE)
                val markers = listOf(
                    "com.android.vending.splits",
                    "com.android.vending.split",
                    "isSplitRequired",
                    "splitRequired"
                )
                markers.any { m -> ascii.contains(m, ignoreCase = true) || utf16.contains(m, ignoreCase = true) }
            }
        }
    }.getOrDefault(false)

    private fun unsupported(message: String): SmaliPatchException =
        SmaliPatchException(SmaliErrorCode.UNSUPPORTED_INPUT, message)

    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
}
