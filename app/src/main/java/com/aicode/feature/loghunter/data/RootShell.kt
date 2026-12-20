package com.aicode.feature.loghunter.data

import android.os.Build
import com.aicode.feature.loghunter.common.Const
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Root 能力层（只在设备已 Root 且用户授权 su 后可用）。
 *
 * Root 模式下能做的事（免 Root 时这些入口会自动置灰并说明原因）：
 * · 一键授予目标应用悬浮窗权限（appops），让全局悬浮窗可用；
 * · 一键授予目标应用存储权限，让 [SDCARD] 这类公共路径真正可写；
 * · 强制停止 / 重新启动目标应用，让新配置立即生效；
 * · 把目标应用私有目录里的日志文件拉回「下载/日志猎手/」并放开权限，主程序即可直接阅读；
 * · 列出目标应用私有目录中的日志文件。
 */
object RootShell {

    @Volatile
    var lastOutput: String = ""

    @Volatile
    var available: Boolean = false

    @Volatile
    var checked: Boolean = false

    /** 单条命令最长执行时间（su 授权弹窗卡住 / 命令死循环时不至于永久挂死） */
    private const val EXEC_TIMEOUT_SEC = 20L

    /** 合法包名：字母数字下划线点，从根上杜绝命令注入 */
    private val PKG_RE = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")

    private fun validPkg(pkg: String): Boolean = PKG_RE.matches(pkg) && pkg.length <= 128

    /**
     * 执行 su 命令。
     * S-3 修复：① 并行读取 stdout/stderr，消除管道缓冲区写满导致的死锁；
     * ② 带超时，到点 destroyForcibly，不再无限等待；
     * ③ pkg 统一走白名单校验，杜绝 shell 注入面。
     */
    fun exec(cmd: String): Pair<Boolean, String> {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val outSb = StringBuilder()
            val errSb = StringBuilder()
            val tOut = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            outSb.append(line).append('\n')
                            line = br.readLine()
                        }
                    }
                }
            }
            val tErr = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(p.errorStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            errSb.append(line).append('\n')
                            line = br.readLine()
                        }
                    }
                }
            }
            tOut.isDaemon = true
            tErr.isDaemon = true
            tOut.start()
            tErr.start()
            val done = p.waitFor(EXEC_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!done) {
                p.destroyForcibly()
                tOut.interrupt()
                tErr.interrupt()
                lastOutput = "命令执行超时（${EXEC_TIMEOUT_SEC}s）"
                return false to lastOutput
            }
            // 等待读取线程收敛（进程已退出，管道会 EOF，通常瞬间完成）
            tOut.join(1000)
            tErr.join(1000)
            val out = outSb.toString()
            val err = errSb.toString()
            lastOutput = (out + "\n" + err).trim()
            val code = p.exitValue()
            val ok = code == 0 && !out.contains("Permission denied")
            // P3-6：旧写法 `(ok || out.isNotBlank() && code == 0)` 会把「stdout 含
            // Permission denied 但退出码 0」的授权失败翻回成功，授权类命令的失败被吞。
            // 现在只认 ok（退出码 0 且输出不含 Permission denied）。
            ok to lastOutput
        } catch (t: Throwable) {
            lastOutput = t.message ?: ""
            false to lastOutput
        }
    }

    /** 异步探测 Root 可用性 */
    fun check(callback: ((Boolean) -> Unit)? = null) {
        Thread {
            val (ok, out) = exec("id")
            available = ok && out.contains("uid=0")
            checked = true
            callback?.invoke(available)
        }.start()
    }

    fun grantOverlay(pkg: String): Pair<Boolean, String> {
        if (!validPkg(pkg)) return false to "非法包名"
        return exec("appops set $pkg SYSTEM_ALERT_WINDOW allow; appops get $pkg SYSTEM_ALERT_WINDOW")
    }

    fun grantStorage(pkg: String): Pair<Boolean, String> {
        if (!validPkg(pkg)) return false to "非法包名"
        return exec(
            "pm grant $pkg android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null; " +
                    "pm grant $pkg android.permission.READ_EXTERNAL_STORAGE 2>/dev/null; " +
                    "appops set $pkg android:legacy_storage allow 2>/dev/null; " +
                    "appops get $pkg android:legacy_storage 2>/dev/null"
        )
    }

    fun forceStop(pkg: String): Pair<Boolean, String> {
        if (!validPkg(pkg)) return false to "非法包名"
        return exec("am force-stop $pkg")
    }

    fun launch(pkg: String): Pair<Boolean, String> {
        if (!validPkg(pkg)) return false to "非法包名"
        val r = exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1")
        if (r.first) return r
        val act = exec("cmd package resolve-activity --brief $pkg | tail -n 1").second.trim()
        return if (act.isNotBlank() && act.contains("/") && !act.contains(";") && !act.contains("$")) {
            exec("am start -n $act")
        } else {
            false to "无法解析启动 Activity"
        }
    }

    fun restart(pkg: String): Pair<Boolean, String> {
        forceStop(pkg)
        Thread.sleep(400)
        return launch(pkg)
    }

    /** 列出目标应用私有目录里的日志文件（兼容 /data/data 与 /data/user/0） */
    fun listPrivateLogs(pkg: String): List<String> {
        if (!validPkg(pkg)) return emptyList()
        val (_, out) = exec(
            "ls -1 /data/data/$pkg/files/日志猎手/ 2>/dev/null; " +
                    "ls -1 /data/user/0/$pkg/files/日志猎手/ 2>/dev/null; " +
                    "ls -1 /data/data/$pkg/files/ 2>/dev/null | head -50"
        )
        return out.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("ls:") }
            .distinct()
    }

    /** 把私有目录日志复制到下载目录，并触发媒体扫描，返回目标目录 */
    fun pullLogs(pkg: String): Pair<Boolean, String> {
        if (!validPkg(pkg)) return false to "非法包名"
        val dest = "/sdcard/Download/${Const.MIRROR_ROOT}/$pkg"
        val r = exec(
            "mkdir -p '$dest'; " +
                    "cp -f /data/data/$pkg/files/日志猎手/* '$dest/' 2>/dev/null; " +
                    "cp -f /data/user/0/$pkg/files/日志猎手/* '$dest/' 2>/dev/null; " +
                    "chmod 644 '$dest'/* 2>/dev/null; ls -1 '$dest'"
        )
        exec("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://$dest >/dev/null 2>&1")
        return r
    }

    /** 重新检测（例如用户刚在 Root 管理器里授权） */
    fun refresh(callback: ((Boolean) -> Unit)? = null) {
        checked = false
        available = false
        check(callback)
    }

    fun deviceInfo(): String {
        val (_, out) = exec("getprop ro.build.version.release; getprop ro.product.model; id")
        return out
    }

    fun isRootedLikely(): Boolean {
        val paths = arrayOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su",
            "/system/app/Superuser.apk", "/system/bin/.ext/.su"
        )
        return paths.any { java.io.File(it).exists() } || Build.TAGS?.contains("test-keys") == true
    }
}
