package com.aicode.feature.loghunter.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.RootDeploy
import com.aicode.feature.loghunter.data.RootShell

/**
 * Root 运行时注入：不改 APK、不需要 Xposed/LSPosed。
 *
 * 原理：把注入器 .so + 运行时 dex 放到 /data/local/tmp/loghunter，
 * 再用 `setprop wrap.<包名>` 让该应用启动时经 wrap 脚本带上 LD_PRELOAD，
 * 注入器在进程内加载 Pine（ART 进程内 Hook 引擎），直接 Hook 运行时加载的类。
 *
 * 因此：签名校验不受影响；加固壳解开后动态加载的真实 dex 同样能被捕获。
 */
class RootInjectActivity : AppCompatActivity() {

    private var pkg: String = ""
    private var disableSelinux = false
    private lateinit var box: LinearLayout
    private lateinit var logView: TextView
    private lateinit var rootState: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pkg = intent.getStringExtra(EXTRA_PKG) ?: ConfigStore.selectedPackages().firstOrNull() ?: ""

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(topBar())
        val scroll = ScrollView(this).apply { isFillViewport = true }
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(40f))
        }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        build()
        RootShell.check { runOnUiThread { build() } }
    }

    private fun topBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            setBackgroundColor(colorAttr(com.google.android.material.R.attr.colorSurface))
        }
        bar.addView(MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "返回"
            textSize = 13f
            insetTop = 0
            insetBottom = 0
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = "Root 注入（不改 APK）"
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10f)
            }
        })
        return bar
    }

    private fun build() {
        box.removeAllViews()
        val ctx = this

        rootState = TextView(ctx).apply {
            textSize = 13f
            setPadding(0, dp(6f), 0, dp(6f))
            text = when {
                !RootShell.checked -> "Root 状态：检测中…"
                RootShell.available -> "Root 状态：su 可用（可以部署）"
                RootShell.isRootedLikely() -> "Root 状态：疑似已 Root，但未授权本应用 su —— 请在 Root 管理器里允许"
                else -> "Root 状态：未 Root —— 本功能不可用，请改用「APK 注入」或模块模式"
            }
            setTextColor(
                if (RootShell.checked && RootShell.available)
                    ctx.getColor(com.aicode.R.color.ok)
                else ctx.getColor(com.aicode.R.color.danger)
            )
        }

        box.addView(sectionCard(ctx, "运行环境", rootState,
            clickRow(ctx, "如何判断有没有 Root", "点这里重新检测 su") {
                RootShell.refresh()
                build()
            }
        ))

        box.addView(sectionCard(ctx, "目标应用",
            clickRow(ctx,
                if (pkg.isEmpty()) "点这里选择目标应用" else AppRepository.nameOf(ctx, pkg),
                if (pkg.isEmpty()) "还没选择" else pkg) { pickApp() },
            sectionHint(ctx, "两种选法：从已安装应用列表选，或手动输入包名（包名可在 MT管理器 → 应用管理 里查看复制）。注入不会改动这个应用的 APK，所以签名校验不受影响；加固壳解开后加载的真实代码同样能被 Hook。")
        ))

        box.addView(sectionCard(ctx, "部署与启用",
            switchRow(ctx, "临时关闭 SELinux 强制", "部分机型 SELinux 会拦住从 /data/local/tmp 加载 .so，注入不生效时可开启", disableSelinux) {
                disableSelinux = it
            },
            buttonsRow(ctx,
                "① 部署文件" to { prepare() },
                "② 启用注入" to { enable() }
            ),
            buttonsRow(ctx,
                "③ 重启应用" to { restart() },
                "停用注入" to { disable() }
            ),
            buttonsRow(ctx,
                "全面自检" to { diagnose() },
                "查看状态" to { showStatus() }
            ),
            buttonsRow(ctx,
                "原理与注意事项" to { TextActivity.open(ctx, "Root 注入说明", notes()) },
                "如何看日志" to { TextActivity.open(ctx, "如何看日志", logHelp()) }
            )
        ))

        logView = TextView(ctx).apply {
            textSize = 12f
            setPadding(0, dp(8f), 0, dp(8f))
        }
        box.addView(logView)
    }

    /**
     * 选择目标应用：已安装列表 或 手动输入包名。
     *
     * 历史缺陷（用户实测「返回之后直接卡死，一直读取应用列表」）：
     * 旧实现 ProgressDialog.show(...) 后从未 dismiss 且不可取消，加载一慢就永久卡住。
     * 现改为可取消进度框 + finally 必定关闭 + 失败有提示。
     */
    private fun pickApp() {
        val ctx = this
        AlertDialog.Builder(ctx)
            .setTitle("选择目标应用")
            .setItems(arrayOf("从已安装应用列表选择", "手动输入包名（可用 MT管理器 等查看）")) { _, which ->
                if (which == 0) pickInstalledApp() else inputPackage()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun inputPackage() {
        val ctx = this
        val et = EditText(ctx).apply {
            setText(pkg)
            setSingleLine()
            hint = "例如 com.example.app"
            setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
        }
        AlertDialog.Builder(ctx)
            .setTitle("手动输入包名")
            .setMessage("在 MT管理器 → 应用管理（或系统设置 → 应用信息）里可以看到包名，复制粘贴到这里即可。")
            .setView(et)
            .setPositiveButton("确定") { _, _ ->
                val v = et.text.toString().trim()
                if (v.isEmpty() || !v.contains('.') || v.contains(' ')) {
                    Toast.makeText(ctx, "包名格式不对：应类似 com.example.app", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                pkg = v
                build()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickInstalledApp() {
        val ctx = this
        val generation = intArrayOf(0)
        val pd = AlertDialog.Builder(ctx)
            .setTitle("正在读取应用列表…")
            .setView(android.widget.ProgressBar(ctx).apply { setPadding(dp(28f), dp(20f), dp(28f), dp(20f)) })
            .setCancelable(true)
            .setNegativeButton("取消") { _, _ -> generation[0]++ }
            .create()
        pd.show()
        Thread {
            var names: Array<String>? = null
            var pkgs: Array<String>? = null
            try {
                val list = AppRepository.load(ctx, false)
                names = list.map { if (it.system) "${it.name}（系统）" else it.name }.toTypedArray()
                pkgs = list.map { it.pkg }.toTypedArray()
            } catch (t: Throwable) {
                runOnUiThread {
                    runCatching { pd.dismiss() }
                    Toast.makeText(ctx, "读取应用列表失败：$t", Toast.LENGTH_LONG).show()
                }
                return@Thread
            }
            runOnUiThread {
                if (generation[0] != 0 || isFinishing || isDestroyed) {
                    runCatching { pd.dismiss() }
                    return@runOnUiThread
                }
                runCatching { pd.dismiss() }
                try {
                    AlertDialog.Builder(ctx)
                        .setTitle("选择要注入的应用")
                        .setItems(names ?: emptyArray()) { _, which ->
                            pkg = pkgs?.getOrNull(which) ?: ""
                            build()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                } catch (_: Throwable) {
                }
            }
        }.start()
    }

    private fun runAsync(label: String, work: (log: (String) -> Unit) -> Unit) {
        if (pkg.isEmpty()) {
            Toast.makeText(this, "请先选择应用", Toast.LENGTH_SHORT).show()
            return
        }
        val sb = StringBuilder("== $label ==\n")
        logView.text = sb.toString()
        Thread {
            work { line ->
                sb.append(line).append('\n')
                runOnUiThread { logView.text = sb.toString() }
            }
        }.start()
    }

    private fun prepare() = runAsync("部署文件") { log ->
        RootDeploy.prepare(applicationContext, disableSelinux, log)
    }

    private fun enable() = runAsync("启用注入") { log ->
        RootDeploy.prepare(applicationContext, disableSelinux, log)
        RootDeploy.enable(pkg, log)
        log("现在打开 $pkg 即可；若没反应，看「下载/日志猎手/模块诊断-$pkg.txt」")
    }

    private fun disable() = runAsync("停用注入") { log ->
        RootDeploy.disable(pkg, log)
    }

    private fun restart() = runAsync("重启应用") { log ->
        RootDeploy.restart(pkg, log)
    }

    private fun showStatus() = runAsync("当前状态") { log ->
        log("root 检测输出：${RootShell.lastOutput}")
        log(RootDeploy.status(pkg))
    }

    private fun diagnose() = runAsync("全面自检") { log ->
        val usePkg = pkg
        val cmds = listOf(
            "id" to "Root 身份",
            "getenforce" to "SELinux 模式（Enforcing 时会拦 /data/local/tmp 的 .so，可开临时关闭）",
            "ls -lZ " + RootDeploy.DIR to "部署文件与 SELinux 上下文（应为 app_data_file 或 u:object_r）",
            "rm -f " + RootDeploy.DIR + "/.loaded" to "清空上次标记",
            "LD_PRELOAD=" + RootDeploy.INJECT_SO + " /system/bin/sh -c 'echo preload-ok'" to
                    "用 shell 实测 LD_PRELOAD 能否加载注入器",
            "cat " + RootDeploy.DIR + "/.loaded" to "标记文件：有内容=注入器确实被加载了（关键）",
            "getprop wrap.$usePkg" to "wrap 属性（应返回 " + RootDeploy.WRAP + "）",
            "ls -l /data/local/tmp/loghunter/lh_inject.dex" to "运行时 dex 是否存在",
            "ps -A | grep -i " + usePkg.substringAfterLast('.') to "目标进程是否存活"
        )
        cmds.forEach { (cmd, desc) ->
            val (ok, out) = RootShell.exec(cmd)
            log("【$desc】\n\$ $cmd\n" + (if (out.isBlank()) "(无输出)" else out) +
                    if (!ok) "\n(退出码非 0)" else "")
        }
        log("自检结束。判断顺序：id 要是 root → .loaded 要有内容 → wrap 属性要对 → 重启应用。")
    }

    private fun logHelp(): String = """
怎么看注入有没有生效（不需要电脑）

1. 在本页点「全面自检」，重点看两段：
   · 标记文件（/data/local/tmp/loghunter/.loaded）—— 有 pid 与时间，说明注入器真的被加载了；
     没有就是 LD_PRELOAD 没生效（多半是 SELinux 或 ROM 不支持 wrap 属性）。
   · wrap 属性 —— 应返回 /data/local/tmp/loghunter/wrap.sh。
2. 目标应用里的 3 个可见信号：
   · 打开应用后弹出「日志猎手已注入：N 类 / M 方法 + 日志路径」；
   · 页面右下角出现悬浮球；点一下展开日志面板；
   · 看不到悬浮球就连按三下音量键。
3. 文件证据：
   · 下载/日志猎手/模块诊断-<包名>.txt —— 模块每一步都写在这里，含“未注入：原因”；
   · 下载/日志猎手/<包名>-日期.log —— 正常记录时这里会有日志。
4. 有电脑的话：adb logcat -s 日志猎手:E，会直接看到“模块已装载 / 未注入：原因 / 战果：N 类 M 方法”。
""".trimIndent()

    private fun notes(): String = """
Root 注入原理（不依赖 Xposed / LSPosed）

1. 把三样东西放进 /data/local/tmp/loghunter/：
   · lh_inject.dex —— 注入运行时（日志引擎、悬浮球、Hook 逻辑）
   · liblh_inject.so —— 注入器（JNI_OnLoad 里加载上面的 dex 并启动）
   · libpine.so —— Pine，ART 进程内 Hook 引擎
   · wrap.sh —— 只做一件事：export LD_PRELOAD=注入器，然后 exec 原命令
2. 用 root 设置：setprop wrap.<包名> /data/local/tmp/loghunter/wrap.sh
   系统启动该应用时会走这个脚本，于是注入器被 LD_PRELOAD 带进进程。
3. 注入器在进程内加载运行时 dex，用 Pine 直接 Hook：
   · ClassLoader.loadClass —— 任何后来加载的类都会经过，包含加固壳解开后动态加载的真实 dex；
   · Instrumentation.callApplicationOnCreate / Activity.onCreate —— 拿到 Application 与当前页面；
   · Activity.dispatchKeyEvent / 页面布局 —— 悬浮球与三连音量键。

因此：
· 不改 APK → 签名校验、完整性校验都不受影响；
· 不依赖任何框架 → 有没有 LSPosed 都能用；
· 运行时 Hook → 壳解开后的真实代码同样能被记录。

部署前提与已知限制

· 必须是真 Root，且本应用被授权 su；
· 部分机型 SELinux 会阻止从 /data/local/tmp 加载 .so：
  已自动尝试 chcon；仍失败时可开启「临时关闭 SELinux 强制」，或改用「APK 注入」；
· 注入发生在应用启动早期，若目标应用已经在运行，需要「重启应用」才会生效；
· Android 版本/厂商对 wrap 属性的支持有差异，若启用后毫无动静：
  看「查看状态」里 getprop wrap.<包名> 是否返回了 wrap.sh 路径，
  以及「下载/日志猎手/模块诊断-<包名>.txt」里有没有“模块已装载”。
""".trimIndent()

    companion object {
        private const val EXTRA_PKG = "pkg"

        fun open(ctx: Context, pkg: String = "") {
            val intent = Intent(ctx, RootInjectActivity::class.java).putExtra(EXTRA_PKG, pkg)
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }
    }
}
