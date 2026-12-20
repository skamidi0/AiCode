package com.aicode.feature.loghunter.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.aicode.feature.loghunter.data.AppRepository
import androidx.fragment.app.Fragment
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.Framework
import com.aicode.feature.loghunter.data.RootShell

/** 悬浮窗与音量键唤出设置。 */
class FloatFragment : Fragment(), Refreshable {

    private var box: LinearLayout? = null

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

    private fun rebuild() {
        val ctx = context ?: return
        val b = box ?: return
        b.removeAllViews()
        val f = ConfigStore.get().float

        val granted = Framework.overlayGranted(ctx)
        b.addView(sectionCard(ctx, "悬浮球",
            sectionHint(ctx,
                if (granted) "已获得悬浮窗权限，将使用全局悬浮窗（跨页面常驻）"
                else "未获得悬浮窗权限：会自动降级为「页面内注入」，把悬浮球挂进当前页面，虚拟分身内同样可用"),
            switchRow(ctx, "启用悬浮窗", "关闭后只能用音量键唤出面板", f.enabled) {
                ConfigStore.update { c -> c.float.enabled = it }
            },
            sectionHint(ctx, "悬浮窗为「页面内注入」：直接挂在当前页面的布局上，不需要悬浮窗权限、不需要 Root，分身框架里同样可用。"),
            sliderRow(ctx, "悬浮球尺寸", 36f, 84f, f.ballSize.toFloat(), 2f) {
                ConfigStore.update { c -> c.float.ballSize = it.toInt() }
            },
            sliderRow(ctx, "悬浮球不透明度", 30f, 100f, f.ballAlpha.toFloat(), 5f) {
                ConfigStore.update { c -> c.float.ballAlpha = it.toInt() }
            },
            switchRow(ctx, "拖动后自动贴边", "", f.snapEdge) { ConfigStore.update { c -> c.float.snapEdge = it } },
            switchRow(ctx, "应用启动即显示悬浮球", "", f.showBallOnStart) {
                ConfigStore.update { c -> c.float.showBallOnStart = it }
            },
            editRow(ctx, "悬浮球文字", f.ballText) { ConfigStore.update { c -> c.float.ballText = it } },
            sliderRow(ctx, "面板高度（占屏幕百分比）", 40f, 100f, f.panelHeight.toFloat(), 2f) {
                ConfigStore.update { c -> c.float.panelHeight = it.toInt() }
            }
        ))

        b.addView(sectionCard(ctx, "面板显示",
            spinnerRow(ctx, "面板主题", listOf("深色", "浅色", "跟随系统"),
                when (f.theme) { "light" -> "浅色"; "system" -> "跟随系统"; else -> "深色" }) {
                val v = when (it) { "浅色" -> "light"; "跟随系统" -> "system"; else -> "dark" }
                ConfigStore.update { c -> c.float.theme = v }
            },
            sliderRow(ctx, "字号", 9f, 20f, f.fontSize.toFloat()) {
                ConfigStore.update { c -> c.float.fontSize = it.toInt() }
            },
            switchRow(ctx, "自动滚动到最新", "", f.autoScroll) { ConfigStore.update { c -> c.float.autoScroll = it } },
            switchRow(ctx, "显示时间", "", f.showTime) { ConfigStore.update { c -> c.float.showTime = it } },
            switchRow(ctx, "显示线程名", "", f.showThread) { ConfigStore.update { c -> c.float.showThread = it } },
            switchRow(ctx, "显示耗时", "", f.showCost) { ConfigStore.update { c -> c.float.showCost = it } },
            switchRow(ctx, "仅在面板打开时记录", "省资源，但关闭面板期间不写日志", f.onlyRecordWhenOpen) {
                ConfigStore.update { c -> c.float.onlyRecordWhenOpen = it }
            }
        ))

        b.addView(sectionCard(ctx, "音量键唤出",
            sectionHint(ctx,
                "悬浮窗没自动出现时用它唤出面板（不需要任何权限）。\n" +
                        "判定方式：相邻两次按键间隔不超过「最大间隔」即累计，凑够次数就唤出；\n" +
                        "另外支持长按唤出。唤出/收起都会弹提示，按键有没有被识别一眼可见。"),
            switchRow(ctx, "启用音量键唤出", "", f.volumeEnabled) {
                ConfigStore.update { c -> c.float.volumeEnabled = it }
            },
            spinnerRow(ctx, "触发按键", listOf("任意音量键", "音量上键", "音量下键"),
                when (f.volumeKey) { "up" -> "音量上键"; "down" -> "音量下键"; else -> "任意音量键" }) {
                val v = when (it) { "音量上键" -> "up"; "音量下键" -> "down"; else -> "any" }
                ConfigStore.update { c -> c.float.volumeKey = v }
            },
            sliderRow(ctx, "连击次数", 2f, 6f, f.volumeCount.toFloat()) {
                ConfigStore.update { c -> c.float.volumeCount = it.toInt() }
            },
            sliderRow(ctx, "相邻两次按键的最大间隔（毫秒，越大越灵敏）", 300f, 2000f,
                f.volumeGapMs.toFloat(), 100f) {
                ConfigStore.update { c -> c.float.volumeGapMs = it.toInt() }
            },
            sliderRow(ctx, "长按唤出（毫秒，0 = 关闭）", 0f, 3000f,
                f.volumeLongPressMs.toFloat(), 100f) {
                ConfigStore.update { c -> c.float.volumeLongPressMs = it.toInt() }
            },
            switchRow(ctx, "按键兜底", "目标应用把按键吃掉时，再从 View 层兜一次（有轻微开销）", f.hookFallbackKeys) {
                ConfigStore.update { c -> c.float.hookFallbackKeys = it }
            },
            switchRow(
                ctx, "拦截按键事件",
                // P3-12：修复前框架路径的 setResult 不写回，此开关只有 Window.Callback
                // 路径生效；现在 Xposed/Pine 路径同样生效。文案按真实行为描述：
                // 连击触发时吞掉最后一次按键，前几下仍会正常改音量。
                "开启后连击触发时会吞掉最后一次按键（音量不再变）；前几下仍会改音量，一般不需要",
                f.volumeConsume
            ) {
                ConfigStore.update { c -> c.float.volumeConsume = it }
            }
        ))

        val rootOk = RootShell.checked && RootShell.available
        b.addView(sectionCard(ctx, "Root 快捷工具（需要 su）",
            sectionHint(ctx,
                // P3-1：旧文案「让全局悬浮窗真正可用」失实（全局悬浮窗未实现，页面内注入
                // 不需要该权限）。改为如实描述这两个授权工具的实际用途。
                if (rootOk) "已获取 root：可一键给目标应用授权悬浮窗/存储权限（页面内注入用不到悬浮窗权限，授权后可让部分机型的系统弹窗正常显示）"
                else "未确认 root：点按会返回具体失败原因（免 Root 时请改用「页面内注入」，同样能用）"
            ),
            buttonsRow(ctx,
                "Root 授权悬浮窗" to { rootRun("授予悬浮窗权限") { pkg -> RootShell.grantOverlay(pkg) } },
                "Root 授权存储" to { rootRun("授予存储权限") { pkg -> RootShell.grantStorage(pkg) } }
            ),
            buttonsRow(ctx,
                "Root 重启应用" to { rootRun("重启应用") { pkg -> RootShell.restart(pkg) } },
                "检测 Root" to { RootShell.check { activity?.runOnUiThread { rebuild() } } }
            )
        ))

        b.addView(sectionCard(ctx, "权限与说明",
            clickRow(ctx, "悬浮窗权限", "不再需要：悬浮球挂在当前页面内，无需任何权限") {
                TextActivity.open(ctx, "悬浮窗说明", floatHelp())
            },
            clickRow(ctx, "使用说明", "三步上手、免权限写日志、常见问题") {
                TextActivity.open(ctx, "使用说明", HelpText.content())
            },
            clickRow(ctx, "自检诊断", "查看框架状态、配置来源与桥接状态") {
                TextActivity.open(ctx, "自检诊断", Framework.diagnose(ctx))
            }
        ))
    }
    /** 对作用域内所有应用执行一条 Root 命令，并把结果展示出来 */
    private fun rootRun(title: String, action: (String) -> Pair<Boolean, String>) {
        val ctx = context ?: return
        val pkgs = ConfigStore.selectedPackages()
        if (pkgs.isEmpty()) {
            Toast.makeText(ctx, "请先在「作用域」里勾选应用", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(ctx, "正在执行：$title", Toast.LENGTH_SHORT).show()
        Thread {
            val sb = StringBuilder()
            pkgs.forEach { pkg ->
                val (ok, out) = action(pkg)
                sb.append(AppRepository.nameOf(ctx, pkg)).append("（").append(pkg).append("）：")
                    .append(if (ok) "成功" else "失败").append('\n')
                if (out.isNotBlank()) sb.append(out.take(300)).append('\n')
                sb.append('\n')
            }
            activity?.runOnUiThread { TextActivity.open(ctx, "$title · 执行结果", sb.toString()) }
        }.start()
    }

    private fun floatHelp(): String = """
悬浮窗为什么不需要权限

· 悬浮球不是系统级悬浮窗，而是**挂在当前页面自己的布局里**（Activity 的内容布局），
  所以不需要 SYSTEM_ALERT_WINDOW，也不需要 Root，在分身/多开环境里同样能显示。
· 本应用已从清单里彻底移除悬浮窗权限，不会再弹出任何授权界面。
· 唤出方式（三选一，都不需要权限）：
  1. 应用启动后悬浮球自动出现在页面上，点一下展开面板；
  2. 连按三下音量键（默认，可在上面改次数与按键）；
  3. 主程序首页「正在记录的应用 → 显示面板」远程唤出。
· 如果还是看不到：
  · 把「悬浮球尺寸」调大、换个页面再试；
  · 打开设置里的「不注入时提示原因」，会直接告诉你为什么没显示；
  · 到「下载/日志猎手/模块诊断-<包名>.txt」看模块每一步的记录。
""".trimIndent()
}
