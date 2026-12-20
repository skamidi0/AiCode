package com.aicode.feature.loghunter.hook

import android.os.Build
import com.aicode.BuildConfig
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.Profile
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * F6：崩溃现场快照。
 *
 * 目标应用崩溃的瞬间，把「事后还原现场」需要的东西一次打齐，落到
 * 「下载/日志猎手/崩溃现场-<包名>-<时间戳>.zip」：
 *  - crash.txt   崩溃线程、异常、完整堆栈
 *  - recent.txt  环形缓冲里最近的调用日志（LogEngine.recent）
 *  - profile.json 当前生效的配置（含规则包勾选、条件记录等）
 *  - device.txt  机型 / 系统 / ABI / 进程 / 引擎 / 模块版本
 *  - diag.txt    模块诊断日志尾部（走到哪一步、为什么）
 *
 * 约束：崩溃处理器里进程即将死去，整个流程必须**快且不抛异常**——
 * 全部 runCatching 包裹，zip 体积有上限，写盘失败只留诊断、绝不影响
 * 原有崩溃流程（old handler 照常调用）。
 */
object CrashSnapshot {

    /** 环形缓冲取样条数 */
    private const val RECENT = 500
    /** 诊断日志尾部取样字节数 */
    private const val DIAG_TAIL = 64 * 1024

    /**
     * 打包并写盘。返回写入的文件名（失败返回 null）。
     * 只应由 CrashTrap 在崩溃处理器里调用。
     */
    fun dump(thread: Thread?, e: Throwable?): String? {
        val ctx = HookEnv.context ?: return null
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        val pkg = HookEnv.effPkg().ifBlank { "unknown" }
        val name = "崩溃现场-$pkg-$ts.zip"
        val bytes = runCatching { buildZip(thread, e, pkg, ts) }.getOrNull() ?: run {
            HookEnv.diag("崩溃快照：打包失败，仅保留诊断日志")
            null
        } ?: return null
        val uri = MediaStoreIo.createBinary(ctx, Const.MIRROR_ROOT, name, bytes, "application/zip")
        if (uri == null) {
            HookEnv.diag("崩溃快照：写盘失败（$name，${bytes.size} 字节已打包）")
            return null
        }
        HookEnv.diag("崩溃快照已生成：$name（${bytes.size} 字节，在「下载/日志猎手/」里）")
        return name
    }

    private fun buildZip(thread: Thread?, e: Throwable?, pkg: String, ts: String): ByteArray {
        val bos = ByteArrayOutputStream(256 * 1024)
        ZipOutputStream(bos).use { zip ->
            zip.putNextEntry(ZipEntry("crash.txt"))
            zip.write(crashText(thread, e, pkg, ts).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("recent.txt"))
            zip.write(recentText().toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("profile.json"))
            val prof = runCatching { HookEnv.profile.toJson().toString(2) }.getOrNull() ?: "{}"
            zip.write(prof.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("device.txt"))
            zip.write(deviceText(pkg, ts).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("diag.txt"))
            zip.write(diagTail().toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("meta.json"))
            zip.write(metaJson(ts).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return bos.toByteArray()
    }

    private fun crashText(thread: Thread?, e: Throwable?, pkg: String, ts: String): String = buildString {
        appendLine("日志猎手 崩溃现场快照")
        appendLine("时间：$ts")
        appendLine("包名：$pkg")
        appendLine("进程：${HookEnv.processName}")
        appendLine("崩溃线程：${thread?.name ?: "?"}（id=${thread?.id ?: "?"}）")
        appendLine()
        appendLine("异常：${e?.javaClass?.name ?: "未知"}")
        appendLine("消息：${e?.message ?: "(无)"}")
        appendLine()
        appendLine("堆栈：")
        appendLine(android.util.Log.getStackTraceString(e ?: Throwable("未知异常")))
        appendLine()
        appendLine("—— 本 zip 由日志猎手 F6 自动生成；配合 recent.txt 可还原崩溃前的调用序列。")
    }

    private fun recentText(): String {
        val recs: List<LogRecord> = runCatching { LogEngine.recent(RECENT) }.getOrNull() ?: emptyList()
        if (recs.isEmpty()) return "（环形缓冲里没有记录）\n"
        val fmt = LogEngine.format
        val sb = StringBuilder()
        recs.forEach { sb.append(it.format(fmt).trimEnd()).append('\n') }
        sb.append("\n—— 共 ").append(recs.size).append(" 条（环形缓冲上限 ")
            .append(HookEnv.config.output.bufferSize).append("）\n")
        return sb.toString()
    }

    private fun deviceText(pkg: String, ts: String): String = buildString {
        appendLine("时间：$ts")
        appendLine("包名：$pkg")
        appendLine("进程：${HookEnv.processName}")
        appendLine("目标包（容器内为真实包名）：${HookEnv.targetPackage}")
        appendLine("机型：${Build.BRAND} ${Build.MODEL}")
        appendLine("系统：Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        appendLine("ABI：${Build.SUPPORTED_ABIS.joinToString(", ")}")
        appendLine("Hook 引擎：${Hookers.current.name()}")
        appendLine("配置来源：${HookEnv.configSource}")
        appendLine("分身/容器环境：${HookEnv.virtualEnv}")
        appendLine("模块版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
        val prof: Profile = HookEnv.profile
        appendLine("方案：${prof.mode}｜捕获：${prof.captureMode}｜安全模式：${prof.safeMode}")
        appendLine("规则包：${prof.rulePacks.joinToString(", ").ifEmpty { "(无)" }}")
        appendLine("条件记录：${prof.conditionRules.size} 条｜调用链：${prof.callChain}｜脱敏：${prof.redact}")
    }

    private fun diagTail(): String {
        val ctx = HookEnv.context ?: return "（无上下文）\n"
        return runCatching {
            val dir = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "日志猎手")
            val f = java.io.File(dir, "模块诊断.txt")
            if (!f.isFile) return@runCatching "（无诊断文件）\n"
            val len = f.length()
            if (len <= 0) return@runCatching "（诊断文件为空）\n"
            java.io.RandomAccessFile(f, "r").use { raf ->
                val start = (len - DIAG_TAIL).coerceAtLeast(0L)
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
        }.getOrNull() ?: "（读取诊断日志失败）\n"
    }

    private fun metaJson(ts: String): String {
        val total = runCatching { LogEngine.total }.getOrDefault(0L)
        return """
        {
          "generator": "日志猎手 F6 崩溃现场快照",
          "module": "${BuildConfig.VERSION_NAME}",
          "time": "$ts",
          "package": "${HookEnv.effPkg()}",
          "process": "${HookEnv.processName}",
          "engine": "${Hookers.current.name()}",
          "totalRecords": $total,
          "recentSampled": $RECENT
        }
        """.trimIndent()
    }
}
