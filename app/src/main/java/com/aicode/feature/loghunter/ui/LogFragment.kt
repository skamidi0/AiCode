package com.aicode.feature.loghunter.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.google.android.material.snackbar.Snackbar
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.DiffTool
import com.aicode.feature.loghunter.data.ExportStore
import com.aicode.feature.loghunter.data.LogRepository
import com.aicode.feature.loghunter.data.SafBus
import com.aicode.feature.loghunter.data.SecureExport
import com.aicode.feature.loghunter.data.StatusStore
import com.aicode.feature.loghunter.hook.MediaStoreIo
import java.io.File

/** 日志入口：列出可查看的日志来源（实时桥接 + 下载目录镜像）。 */
class LogFragment : Fragment(), Refreshable {

    private var box: LinearLayout? = null

    /** 导出目录授权：一次选择，长期可写，不需要任何存储权限、不需要 Root */
    private val pickDir = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        ExportStore.save(ctx, uri)
        Toast.makeText(ctx, "已设置导出目录：${ExportStore.savedPath(ctx)}", Toast.LENGTH_LONG).show()
        rebuild()
    }

    /** P1-2：镜像目录树授权——授权后主程序可读回目标应用写入的下载目录日志 */
    private val pickMirrorTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        val ok = SafBus.onPicked(ctx, uri)
        Toast.makeText(
            ctx,
            if (ok) "已授权镜像目录，现在可以查看下载/日志猎手/ 下的日志了" else "授权失败，请重试",
            Toast.LENGTH_LONG
        ).show()
        rebuild()
    }

    /** 加密导出：选 .lhz 文件（解密查看用） */
    private val pickLhz = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        val input = EditText(ctx).apply {
            hint = "输入解密口令"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(ctx)
            .setTitle("解密 .lhz")
            .setMessage("口令错误会解不开（GCM 校验），不会得到乱码。")
            .setView(input)
            .setPositiveButton("解密") { _, _ ->
                val pwd = input.text.toString()
                Thread {
                    val text = runCatching {
                        ctx.contentResolver.openInputStream(uri)?.use { ins ->
                            val tmp = File(ctx.cacheDir, "dec.lhz")
                            tmp.outputStream().use { outs -> ins.copyTo(outs) }
                            SecureExport.decrypt(tmp, pwd)
                        }
                    }.getOrNull()
                    activity?.runOnUiThread {
                        if (text.isNullOrBlank()) {
                            Toast.makeText(ctx, "解密失败：口令错误或文件损坏", Toast.LENGTH_LONG).show()
                        } else {
                            TextActivity.open(ctx, "解密结果", text)
                        }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 双 run 对比：依次选两个导出的日志文件（先运行的选第一个） */
    private var diffPickStage = 0
    private var diffTextA: String? = null

    private val pickDiffA = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        diffTextA = runCatching {
            ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (diffTextA.isNullOrBlank()) {
            Toast.makeText(ctx, "读取失败，换一个文件试试", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        Toast.makeText(ctx, "第一个文件已读入，请选择第二次运行的日志", Toast.LENGTH_LONG).show()
        runCatching { pickDiffB.launch(arrayOf("*/*")) }
    }

    private val pickDiffB = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ctx = context ?: return@registerForActivityResult
        val a = diffTextA
        if (uri == null || a == null) return@registerForActivityResult
        val b = runCatching {
            ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (b.isNullOrBlank()) {
            Toast.makeText(ctx, "读取失败，换一个文件试试", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        val result = DiffTool.compare(DiffTool.fromPlainText(a), DiffTool.fromPlainText(b))
        TextActivity.open(ctx, "运行对比结果", result.summary())
    }

    private fun startDiff() {
        diffTextA = null
        Toast.makeText(requireContext(), "请选择第一次运行的日志文件", Toast.LENGTH_LONG).show()
        runCatching { pickDiffA.launch(arrayOf("*/*")) }
    }

    /** 加密导出全部日志为 .lhz */
    private fun askEncryptExport() {        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "设置口令（至少 8 位，牢记，无法找回）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(ctx)
            .setTitle("加密导出")
            .setMessage("AES-256-GCM 加密，PBKDF2 派生密钥。得到的 .lhz 只能用本 App 解密。")
            .setView(input)
            .setPositiveButton("导出并分享") { _, _ ->
                val pwd = input.text.toString()
                if (pwd.length < 8) {
                    Toast.makeText(ctx, "口令至少 8 位", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Thread {
                    val all = ArrayList<com.aicode.feature.loghunter.common.LogRecord>()
                    LogRepository.packages(ctx).forEach { all.addAll(LogRepository.readAll(ctx, it)) }
                    val file = SecureExport.encrypt(
                        ctx, "日志猎手-加密-${LogRepository.stamp()}.lhz",
                        all, ConfigStore.get().output.format, pwd
                    )
                    activity?.runOnUiThread {
                        if (file == null) {
                            Toast.makeText(ctx, "加密导出失败（没有日志？）", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(ctx, "已加密 ${all.size} 条，选择分享方式", Toast.LENGTH_SHORT).show()
                            shareFile(ctx, file)
                        }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val scroll = ScrollView(ctx)
        val b = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12f), ctx.dp(8f), ctx.dp(12f), ctx.dp(40f))
        }
        scroll.addView(b)
        box = b
        return scroll
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun refresh() {
        rebuild()
    }

    /**
     * 日志页刷新。
     *
     * 历史缺陷（用户实测「有时候会卡死」）：旧实现把读文件、MediaStore 查询、
     * 状态 JSON 全放在主线程，日志一多切到本页就卡住。现在后台线程取数，
     * 主线程只负责搭视图。
     */
    private fun rebuild() {
        val ctx = context ?: return
        val b = box ?: return
        b.removeAllViews()
        Thread {
            val snap = runCatching {
                val pkgs = LogRepository.packages(ctx).map { p ->
                    p to LogRepository.dates(ctx, p).sumOf { LogRepository.countFile(ctx, p, it) }
                }
                LogSnap(
                    total = pkgs.sumOf { it.second },
                    pkgs = pkgs,
                    running = StatusStore.all(ctx).filter { StatusStore.alive(it.second) },
                    mirrors = (LogRepository.mirrorFiles(ctx).map { it.first } +
                            SafBus.list(ctx).map { it.first })
                        .distinctBy { it }
                        .filter { it != Const.MIRROR_CONFIG_NAME },
                    safOk = SafBus.usable(ctx),
                    hasDir = ExportStore.usable(ctx),
                    dirPath = ExportStore.savedPath(ctx)
                )
            }.onFailure { com.aicode.feature.loghunter.common.AppLog.e("日志页数据加载失败", it) }.getOrNull()
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                render(ctx, b, snap)
            }
        }.start()
    }

    /** 日志页一次刷新所需的全部数据（后台线程填充） */
    private class LogSnap(
        val total: Int,
        val pkgs: List<Pair<String, Int>>,
        val running: List<Pair<String, org.json.JSONObject>>,
        val mirrors: List<String>,
        val safOk: Boolean,
        val hasDir: Boolean,
        val dirPath: String
    )

    private fun render(ctx: android.content.Context, b: LinearLayout, snap: LogSnap?) {
        val total = snap?.total ?: 0
        b.addView(sectionTitle(ctx, "导出日志（不需要 Root）"))
        b.addView(sectionHint(ctx,
            "主程序已收到 $total 条日志。导出会同时写入你指定的导出目录和「下载/日志猎手/导出」，" +
                    "两处都能用文件管理器直接打开。"))
        val hasDir = snap?.hasDir == true
        b.addView(clickRow(ctx,
            if (hasDir) "导出目录：${snap?.dirPath}" else "还没设置导出目录（点击选择）",
            "用系统文件选择器选一个文件夹，一次授权长期有效") {
            runCatching { pickDir.launch(null) }
        })
        b.addView(buttonsRow(ctx,
            "导出全部日志" to { doExport(null) },
            "分享" to { doExport(null); },
            "加密导出" to { askEncryptExport() }
        ))
        b.addView(buttonsRow(ctx,
            "解密查看 .lhz" to { runCatching { pickLhz.launch(arrayOf("*/*")) } },
            "运行对比" to { startDiff() }
        ))
        b.addView(sectionHint(ctx,
            "看不到日志？说明 Hook 进程还没把日志推回来：确认目标应用已重启、且首页「正在记录的应用」里有它。"))

        b.addView(sectionTitle(ctx, "实时日志（由 Hook 进程推回）"))
        b.addView(sectionHint(ctx, "需要在设置里开启「推回主程序」，并保持主程序与目标应用都在运行"))

        val pkgs = snap?.pkgs ?: emptyList()
        if (pkgs.isEmpty()) {
            b.addView(sectionHint(ctx, "暂无。先到「作用域」勾选应用，再重启目标应用。"))
        } else {
            pkgs.forEach { (pkg, count) ->
                b.addView(clickRow(
                    ctx,
                    AppRepository.nameOf(ctx, pkg),
                    "$pkg · $count 条"
                ) {
                    LogViewerActivity.open(ctx, pkg)
                })
            }
            b.addView(buttonsRow(ctx,
                "导出全部" to { exportAll() },
                "清空全部" to {
                    LogRepository.clearAll(ctx)
                    rebuild()
                    Snackbar.make(requireView(), "已清空主程序内的日志", Snackbar.LENGTH_SHORT).show()
                }
            ))
        }

        b.addView(sectionTitle(ctx, "日志文件在哪（Hook 进程实时上报）"))
        val running = snap?.running ?: emptyList()
        if (running.isEmpty()) {
            b.addView(sectionHint(ctx, "暂无运行中的目标应用。默认路径为：Android/data/目标包名/files/日志猎手/目标包名-日期.log"))
        } else {
            running.forEach { (pkg, o) ->
                val file = o.optString("file", "")
                b.addView(clickRow(ctx, AppRepository.nameOf(ctx, pkg),
                    if (file.isBlank()) "未开启文件输出（仅面板 / Logcat）"
                    else "$file（${o.optLong("bytes", 0L) / 1024} KB）") {
                    if (file.isNotBlank()) copyToClipboard(ctx, file, "已复制路径")
                })
            }
            b.addView(buttonsRow(ctx,
                "复制日志路径" to {
                    val first = running.mapNotNull { it.second.optString("file", "").ifBlank { null } }.firstOrNull()
                    if (first == null) Toast.makeText(ctx, "当前没有开启文件输出", Toast.LENGTH_SHORT).show()
                    else copyToClipboard(ctx, first, "已复制路径")
                },
                "刷新" to { rebuild() }
            ))
        }

        b.addView(sectionTitle(ctx, "下载目录镜像"))
        b.addView(sectionHint(ctx, "路径：下载/${Const.MIRROR_ROOT}/，Android 10 及以上通过 MediaStore 写入，无需存储权限"))
        // P1-2 修复：Android 10+ 主程序读不到目标应用写入的 Downloads 文件。
        // 原生 MediaStore 读不到时，引导用户授权目录树走 SAF 读回。
        val safOk = snap?.safOk == true
        if (!safOk) {
            b.addView(clickRow(ctx,
                "授权读取「下载/${Const.MIRROR_ROOT}/」（点此授权）",
                "Android 10 起主程序读不到其他应用写的下载目录文件；授权一次后即可在这里直接查看镜像日志") {
                runCatching { pickMirrorTree.launch(null) }
            })
        }
        val mirrors = snap?.mirrors ?: emptyList()
        if (mirrors.isEmpty()) {
            b.addView(sectionHint(ctx,
                if (safOk) "暂无镜像文件。可在设置里开启「同步到下载目录」。"
                else "暂无镜像文件。可在设置里开启「同步到下载目录」；若已开启仍看不到，请先完成上方的目录授权。"))
        } else {
            mirrors.forEach { name ->
                b.addView(clickRow(ctx, name, "下载/${Const.MIRROR_ROOT}/$name") {
                    LogViewerActivity.openMirror(ctx, name)
                })
            }
        }
    }

    private fun exportAll() {
        val ctx = context ?: return
        val pkgs = LogRepository.packages(ctx)
        val all = ArrayList<com.aicode.feature.loghunter.common.LogRecord>()
        pkgs.forEach { all.addAll(LogRepository.readAll(ctx, it)) }
        if (all.isEmpty()) {
            Snackbar.make(requireView(), "还没有任何日志", Snackbar.LENGTH_SHORT).show()
            return
        }
        val cfg = ConfigStore.get()
        val zip = cfg.ui.exportFormat == "zip"
        val base = "日志猎手-${LogRepository.stamp()}"
        val file = if (zip) LogRepository.exportZip(ctx, "$base.zip", all, cfg.output.format)
        else LogRepository.exportFile(ctx, "$base.txt", all, cfg.output.format)
        Snackbar.make(requireView(), "已导出 ${all.size} 条", Snackbar.LENGTH_SHORT).show()
        shareFile(ctx, file)
    }

    /** 收集指定包（或全部）的日志并导出 */
    private fun doExport(pkg: String?) {
        val ctx = context ?: return
        val pkgs = if (pkg == null) LogRepository.packages(ctx) else listOf(pkg)
        val all = ArrayList<com.aicode.feature.loghunter.common.LogRecord>()
        pkgs.forEach { all.addAll(LogRepository.readAll(ctx, it)) }
        if (all.isEmpty()) {
            Toast.makeText(
                ctx,
                "主程序还没收到任何日志。若首页「正在记录的应用」有目标应用，说明桥接没通，可在设置里改走下载目录镜像。",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val cfg = ConfigStore.get()
        val name = "日志猎手-${LogRepository.stamp()}.txt"
        val sb = StringBuilder()
        all.sortedBy { it.timeMs }.forEach { sb.append(it.format(cfg.output.format)) }
        val text = sb.toString()

        var ok = false
        val where = ArrayList<String>()
        // 1) 用户授权的目录（免权限、免 Root）
        if (ExportStore.usable(ctx) && ExportStore.write(ctx, name, "text/plain", text)) {
            ok = true
            where.add(ExportStore.savedPath(ctx) + "/" + name)
        }
        // 2) 下载/日志猎手/导出（主程序自己写，文件管理器可见）
        val uri = MediaStoreIo.create(ctx, Const.MIRROR_ROOT + "/导出", name, text)
        if (uri != null) {
            ok = true
            where.add("下载/${Const.MIRROR_ROOT}/导出/$name")
        }
        // 3) 再分享一份，方便直接发出去
        runCatching {
            val f = LogRepository.exportFile(ctx, name, all, cfg.output.format)
            shareFile(ctx, f)
        }

        Toast.makeText(
            ctx,
            if (ok) "已导出 ${all.size} 条：\n${where.joinToString("\n")}"
            else "导出失败：请先点上面一行设置导出目录",
            Toast.LENGTH_LONG
        ).show()
    }
}
