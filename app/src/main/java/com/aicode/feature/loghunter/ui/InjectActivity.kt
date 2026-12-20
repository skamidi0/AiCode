package com.aicode.feature.loghunter.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.data.ApkInjector
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore
import java.io.File

/**
 * APK 离线注入：选应用 → 生成注入版 APK → 安装。
 * 不依赖 Root、不依赖 Xposed/LSPosed、不需要任何权限（安装需要系统确认）。
 */
class InjectActivity : AppCompatActivity() {

    private var pkg: String = ""
    /** 用文件管理器直接选的 APK 文件（优先于按包名取已安装应用） */
    private var srcPath: String = ""
    private var srcLabel: String = ""
    private var outFile: File? = null
    private val p: Profile = ConfigStore.get().defaultProfile.copy()
    private lateinit var box: LinearLayout
    private lateinit var logView: TextView
    private lateinit var btnInstall: MaterialButton

    /** 用第三方文件管理器（MT管理器/系统文件等）选择 APK 文件 */
    private val pickApkFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ctx = this
        if (uri == null) return@registerForActivityResult
        Toast.makeText(ctx, "正在读取所选 APK…", Toast.LENGTH_SHORT).show()
        Thread {
            val dst = File(cacheDir, "picked_${System.currentTimeMillis()}.apk")
            val ok = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    dst.outputStream().use { out -> input.copyTo(out) }
                } ?: throw java.io.IOException("打不开所选文件")
            }.isSuccess
            runOnUiThread {
                if (!ok || !dst.exists() || dst.length() <= 0) {
                    Toast.makeText(ctx, "读取失败：这个文件不像有效的 APK", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                srcPath = dst.absolutePath
                srcLabel = queryDisplayName(uri) ?: dst.name
                pkg = ""
                build()
                Toast.makeText(ctx, "已选择：$srcLabel", Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun queryDisplayName(uri: android.net.Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    } catch (_: Throwable) { null }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pkg = intent.getStringExtra(EXTRA_PKG) ?: ""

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
            text = "APK 注入（免框架）"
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

        box.addView(sectionCard(ctx, "目标应用",
            clickRow(ctx,
                when {
                    srcPath.isNotBlank() -> "APK 文件：$srcLabel"
                    pkg.isEmpty() -> "点这里选择要注入的应用或 APK 文件"
                    else -> AppRepository.nameOf(ctx, pkg)
                },
                when {
                    srcPath.isNotBlank() -> "来自第三方管理器选择（点这里可改选）"
                    pkg.isEmpty() -> "还没选择"
                    else -> pkg
                }) { pickApp() },
            sectionHint(ctx, "两种选法：① 从已安装应用列表选（自动取其 APK）；② 用第三方文件管理器（MT管理器/系统文件等）直接选一个 APK 文件——下载目录里的安装包也能直接注入。注入会把日志代码写进这个 APK，生成一个「修改版」，装上即可出日志，全程不需要 Root 与框架。")
        ))

        box.addView(sectionCard(ctx, "注入范围",
            editRow(ctx, "类名包含（一行一个，留空=全部类）", p.classInclude, multiline = true) { p.classInclude = it },
            editRow(ctx, "类名排除", p.classExclude, multiline = true) { p.classExclude = it },
            editRow(ctx, "方法名包含（正则）", p.methodInclude) { p.methodInclude = it },
            switchRow(ctx, "注入构造方法", "", p.hookCtor) { p.hookCtor = it },
            switchRow(ctx, "注入静态初始化", "", p.hookClinit) { p.hookClinit = it },
            sliderRow(ctx, "每个方法最多记录几个参数", 0f, 8f, p.maxParams.toFloat()) { p.maxParams = it.toInt() },
            sectionHint(ctx, "参数越少的类、越小的范围，注入越快、运行越稳。建议先填具体包名，例如 com.example.**")
        ))

        box.addView(sectionCard(ctx, "输出方式",
            switchRow(ctx, "写入日志文件", "应用专属目录，不需要存储权限", ConfigStore.get().output.writeFile) {
                ConfigStore.update { c -> c.output.writeFile = it }
            },
            switchRow(ctx, "同时输出到 Logcat", "", ConfigStore.get().output.logcat) {
                ConfigStore.update { c -> c.output.logcat = it }
            },
            switchRow(ctx, "同步到下载目录", "Android 10 以上不需要存储权限", ConfigStore.get().output.mirrorDownloads) {
                ConfigStore.update { c -> c.output.mirrorDownloads = it }
            }
        ))

        box.addView(sectionCard(ctx, "执行",
            buttonsRow(ctx,
                "开始注入" to { run() },
                "注意事项" to { TextActivity.open(ctx, "注入注意事项", notes()) }
            )
        ))

        logView = TextView(ctx).apply {
            textSize = 12f
            setPadding(0, dp(8f), 0, dp(8f))
            setTextColor(colorAttr(com.google.android.material.R.attr.colorOnSurface))
        }
        box.addView(logView)

        btnInstall = MaterialButton(this).apply {
            text = "安装注入版"
            textSize = 13f
            isEnabled = false
            setOnClickListener { install() }
        }
        box.addView(btnInstall)
    }

    /**
     * 选择目标：已安装应用 或 第三方管理器选的 APK 文件。
     *
     * 历史缺陷（用户实测「返回之后直接卡死，一直读取应用列表」）：
     * 旧实现用 ProgressDialog.show(...) 后**从未 dismiss**，对话框又设为不可取消，
     * 列表加载一慢（或线程抛异常）界面就永久卡在「正在读取应用列表」。
     * 现改为：可取消的进度框 + finally 里必定关闭 + 失败有提示，任何路径都不会卡死。
     */
    private fun pickApp() {
        val ctx = this
        AlertDialog.Builder(ctx)
            .setTitle("选择注入目标")
            .setItems(arrayOf("从已安装应用列表选择", "用文件管理器选择 APK 文件")) { _, which ->
                if (which == 0) pickInstalledApp() else pickApkFileFromManager()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickApkFileFromManager() {
        try {
            // 多兜几个 MIME：部分文件管理器把 apk 报成 zip/octet-stream，只认 apk 会选不了
            pickApkFile.launch(arrayOf(
                "application/vnd.android.package-archive",
                "application/zip",
                "application/octet-stream",
                "*/*"
            ))
        } catch (t: Throwable) {
            Toast.makeText(this, "拉起文件选择器失败：$t（可改用已安装应用列表）", Toast.LENGTH_LONG).show()
        }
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
                // 已取消 / 页面已销毁：只关框，不弹列表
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
                            srcPath = ""
                            build()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                } catch (_: Throwable) {
                }
            }
        }.start()
    }

    private fun run() {
        val ctx = this
        val src: String
        when {
            srcPath.isNotBlank() -> src = srcPath
            pkg.isNotEmpty() -> {
                val info = try {
                    packageManager.getApplicationInfo(pkg, 0)
                } catch (t: Throwable) {
                    Toast.makeText(ctx, "读取应用失败：$t", Toast.LENGTH_SHORT).show()
                    return
                }
                src = info.sourceDir
            }
            else -> {
                Toast.makeText(ctx, "请先选择应用或 APK 文件", Toast.LENGTH_SHORT).show()
                return
            }
        }
        val label = if (srcPath.isNotBlank()) srcLabel else pkg
        val out = File(getExternalFilesDir("注入版"), "${label.replace('.', '_').replace('[', '_').replace(']', '_')}-注入版.apk")
        out.parentFile?.mkdirs()
        logView.text = "开始注入…\n源 APK：$src\n"
        btnInstall.isEnabled = false

        Thread {
            val text = StringBuilder()
            val ok = ApkInjector.inject(
                applicationContext, src, out, p
            ) { line ->
                text.append(line).append('\n')
                runOnUiThread { logView.text = text.toString() }
            }
            runOnUiThread {
                if (ok) {
                    outFile = out
                    btnInstall.isEnabled = true
                    Toast.makeText(this, "注入完成：${out.name}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "注入失败，请看上面的日志", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun install() {
        val f = outFile ?: return
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, com.aicode.feature.loghunter.common.Const.FILE_AUTHORITY, f
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "拉起安装失败：$t", Toast.LENGTH_LONG).show()
        }
    }

    private fun notes(): String = """
注入版安装注意事项

1. 注入版与原应用**包名相同、签名不同**，所以安装前必须先卸载原应用（会清除它的应用数据，请先备份）。
   这是安卓的签名校验规则，不是本工具的限制。
2. 注入版自带：方法调用日志、参数值、日志文件（应用专属目录，无需存储权限）、
   页面内悬浮球（无需悬浮窗权限）、三连音量键唤出面板。
3. 注入只改 dex，不改资源与清单；加固/加壳的应用（360、腾讯加固等）可能注入失败或运行异常。
4. 注入耗时取决于 APK 大小与方法数量，几十秒到几分钟不等，请耐心等待日志输出。
5. 如果注入后应用闪退，多半是某个被注入的方法寄存器不足导致的（已自动跳过这类方法），
   可缩小类名范围后重试。
6. 注入版仅用于调试你自己或已授权的应用，请勿用于侵犯他人权益的用途。
""".trimIndent()

    companion object {
        private const val EXTRA_PKG = "pkg"

        fun open(ctx: Context, pkg: String = "") {
            val intent = Intent(ctx, InjectActivity::class.java).putExtra(EXTRA_PKG, pkg)
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }
    }
}
