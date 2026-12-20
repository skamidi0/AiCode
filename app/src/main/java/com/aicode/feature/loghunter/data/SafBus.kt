package com.aicode.feature.loghunter.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/**
 * SAF 回读总线（2.3 新增，修复 2.2.0 P1-2）。
 *
 * 背景：Android 10+ 分区存储下，应用只能读回**自己**写入的 Downloads 文件。
 * Hook 进程以「目标应用」身份通过 MediaStore 写入「下载/日志猎手/」的日志镜像，
 * 主程序以「日志猎手」身份直接 openInputStream 会静默失败——这就是
 * 「Hook 明明在写、主程序就是看不到」的直接断点。
 *
 * 正解：让用户用系统文件选择器授权「下载/日志猎手/」目录树一次（长期有效），
 * 之后主程序通过 DocumentsContract 读取，既不需要存储权限也不需要 Root。
 *
 * 读取顺序约定（调用方）：
 *   1. 原生 MediaStore 路径（能读到就赚到：目标应用就是自己、或 Android 9 及以下）；
 *   2. SAF 授权树（P1-2 的主通道）；
 *   3. 都没有 → 提示用户去授权，给出一键入口。
 */
object SafBus {

    private const val PREF = "loghunter_safbus"
    private const val KEY_URI = "mirror_tree_uri"

    /** 已授权的镜像目录树 URI */
    fun treeUri(ctx: Context): Uri? {
        val s = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_URI, null)
        return if (s.isNullOrBlank()) null else Uri.parse(s)
    }

    /**
     * 授权方式说明：ActivityResultContracts.OpenDocumentTree 的 launch 输入是
     * Uri?（初始目录，可为 null），**不是 Intent**。调用方直接
     * `launcher.launch(null)` 即可；EXTRA_INITIAL_URI 在该 contract 下不可用，
     * 用户需在文件选择器里手动进入「下载/日志猎手/」（一次性操作，之后长期有效）。
     */
    fun usable(ctx: Context): Boolean = treeUri(ctx) != null

    /** 用户选完目录后调用：持久化授权并返回是否成功 */
    fun onPicked(ctx: Context, uri: Uri): Boolean {
        val ok = runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.isSuccess
        if (ok) {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_URI, uri.toString()).apply()
        }
        return ok
    }

    fun clear(ctx: Context) {
        val u = treeUri(ctx)
        if (u != null) {
            runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** 递归列出授权树下的所有文件：返回 (显示名, 文档 URI) */
    fun list(ctx: Context): List<Pair<String, Uri>> {
        val root = treeUri(ctx)?.let { DocumentFile.fromTreeUri(ctx, it) } ?: return emptyList()
        val out = ArrayList<Pair<String, Uri>>()
        walk(ctx, root, "", out, 0)
        return out
    }

    private fun walk(
        ctx: Context,
        dir: DocumentFile,
        prefix: String,
        out: MutableList<Pair<String, Uri>>,
        depth: Int
    ) {
        if (depth > 4) return
        runCatching {
            dir.listFiles().forEach { f ->
                val name = prefix + f.name
                if (f.isDirectory) {
                    walk(ctx, f, "$name/", out, depth + 1)
                } else {
                    out.add(name to f.uri)
                }
            }
        }
    }

    /** 读授权树内某个文件（按显示名匹配，取第一个） */
    fun readText(ctx: Context, name: String): String? {
        val hit = list(ctx).firstOrNull { it.first == name || it.first.endsWith("/$name") } ?: return null
        return runCatching {
            ctx.contentResolver.openInputStream(hit.second)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
    }

    /** 读全部文本（供日志页展示镜像内容） */
    fun readAllText(ctx: Context): List<Pair<String, String>> =
        list(ctx).mapNotNull { (name, uri) ->
            val text = runCatching {
                ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            if (text.isNullOrBlank()) null else name to text
        }
}
