package com.aicode.feature.loghunter.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.hook.MediaStoreIo

/**
 * 注入通道三态。
 *
 * 历史缺陷（2.2.0 P0-1）：主程序用 Class.forName("de.robv.android.xposed.XposedBridge")
 * 自检框架，而 Xposed API 以 compileOnly 方式引入（运行时由框架提供，APK 内无此类定义），
 * 标准 LSPosed 用法下该检测恒为 false，导致误报「当前环境无法 Hook」并禁用总开关。
 *
 * 修正原则：主程序**无法**自检模块是否被框架加载（模块代码跑在目标进程里），
 * 能拿到的最强信号是「桥接是否可达」；其余情况只能检测框架管理器/分身框架是否安装，
 * 给用户明确引导，而不是替用户下「无法 Hook」的结论。
 */
enum class FrameworkState { ALIVE, UNKNOWN, NONE }

data class FrameworkReport(
    val state: FrameworkState,
    val title: String,
    val detail: String
)

/** 已知的 Xposed 系框架管理器包名（LSPosed / 原版 Xposed / EdXposed 安装器） */
private val FRAMEWORK_MANAGERS = listOf(
    "io.github.lsposed.manager",
    "org.lsposed.manager",
    "de.robv.android.xposed.installer",
    "com.android.simplify.xposedinstaller"
)

/** 框架环境检测与自检报告。 */
object Framework {

    private fun pkgInstalled(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * 注入通道检测（三态，绝不误报「无法 Hook」）。
     * 调用方应容忍其在主线程执行：只查固定包名 + 读缓存，不做全量枚举。
     */
    fun detect(ctx: Context): FrameworkReport {
        // 1) 强信号：有 Hook 进程通过桥接上报过心跳 → 模块确实已被框架加载并工作
        val alive = runCatching { StatusStore.all(ctx).filter { StatusStore.alive(it.second) } }.getOrNull().orEmpty()
        if (alive.isNotEmpty()) {
            return FrameworkReport(
                FrameworkState.ALIVE, "通道可用",
                "桥接正常：${alive.size} 个目标进程正在上报心跳，模块已在目标进程内生效。"
            )
        }
        // 2) 框架管理器已安装 → 模块大概率可用，但主程序无法验证启用状态，引导用户确认
        val managers = FRAMEWORK_MANAGERS.filter { pkgInstalled(ctx, it) }
        if (managers.isNotEmpty()) {
            return FrameworkReport(
                FrameworkState.UNKNOWN, "待确认",
                "已检测到框架管理器（${managers.joinToString("、")}）。\n" +
                    "主程序无法自检模块启用状态，请打开框架的模块列表确认两点：\n" +
                    "① 本模块已启用；② 作用域勾选了目标应用。\n" +
                    "确认后重启目标应用，本状态会变为「通道可用」。"
            )
        }
        // 3) 分身框架已安装（复用 Env 的缓存结果，避免主线程全量枚举）
        val virtuals = Env.peek()?.virtualNames ?: emptyList()
        if (virtuals.isNotEmpty()) {
            return FrameworkReport(
                FrameworkState.UNKNOWN, "待确认",
                "检测到分身框架：${virtuals.take(3).joinToString("、")}。\n" +
                    "请打开分身框架的「模块管理」勾选本模块，并把作用域勾到分身内的目标应用\n" +
                    "（配置仍配在原版应用上）。"
            )
        }
        // 4) 无任何迹象：如实说明需要先获得注入通道
        return FrameworkReport(
            FrameworkState.NONE, "无通道",
            "未检测到 LSPosed / 分身框架等注入通道。\n" +
                "Hook 能力由框架提供，可用以下任意一种：\n" +
                "· LSPosed（需 Root，功能最全）\n" +
                "· 分身框架（免 Root，把本模块加进分身的模块管理）\n" +
                "· APK 离线注入（免 Root 免框架，对安装包重新签名后注入，见使用说明）"
        )
    }

    /** 兼容旧调用点：返回 (是否可用, 描述)。UNKNOWN 视为「可能可用」。 */
    fun detect(): Pair<Boolean, String> {
        // 无 Context 时无法检测，交调用方使用 detect(ctx)；这里给出保守提示
        return true to "请在设置页查看完整的注入通道状态"
    }

    fun overlayGranted(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            Settings.canDrawOverlays(ctx)
        } catch (_: Throwable) {
            false
        }
    }

    fun bridgeAlive(ctx: Context): String {
        return try {
            val uri = Uri.parse("content://${Const.BRIDGE_AUTHORITY}")
            val bundle = ctx.contentResolver.call(uri, Const.BRIDGE_METHOD_PING, null, null)
            bundle?.getString(Const.BRIDGE_KEY_JSON) ?: "桥接返回为空"
        } catch (t: Throwable) {
            "桥接不可用：${t.message}"
        }
    }

    fun diagnose(ctx: Context): String {
        val sb = StringBuilder()
        val fw = detect(ctx)
        val cfg = ConfigStore.get()

        val env = Env.detect(ctx)
        sb.append("【跨进程注入通道】\n")
        sb.append("  通道状态：").append(
            when (env.state) {
                "alive" -> "可用（桥接已连通）"
                "unknown" -> "待确认（通道大概率存在，按提示操作后确认）"
                else -> "无通道（需要先安装框架）"
            }
        ).append('\n')
        sb.append("  通道类型：").append(env.channel).append('\n')
        sb.append("  ").append(env.detail.replace("\n", "\n  ")).append('\n')
        if (env.virtual) sb.append("  分身框架：").append(env.virtualNames.joinToString("、")).append('\n')
        sb.append('\n')

        sb.append("【框架状态】\n")
        sb.append(when (fw.state) {
            FrameworkState.ALIVE -> "  正常：${fw.title}\n"
            FrameworkState.UNKNOWN -> "  待确认：${fw.title}\n"
            FrameworkState.NONE -> "  无通道\n"
        })
        sb.append("  ").append(fw.detail.replace("\n", "\n  ")).append('\n')
        sb.append("  说明：注入能力由 Xposed / LSPosed / LSPatch / 分身框架提供；主程序只能检测\n")
        sb.append("  「桥接是否可达」，无法直接读取模块在目标进程内的启用状态，框架侧确认步骤见「使用说明」。\n\n")

        sb.append("【作用域】\n")
        sb.append("  3.0 起默认对所有应用生效（作用域与 Hook 机制解耦），此处列表用于精细配置。\n")
        sb.append("  已选择 ${cfg.scopes.size} 个应用")
        if (cfg.scopeAll) sb.append("（并已开启“对所有应用生效”）")
        sb.append("\n")
        cfg.scopes.keys.take(20).forEach { sb.append("  · ").append(it).append('\n') }
        if (cfg.scopes.size > 20) sb.append("  …其余 ${cfg.scopes.size - 20} 个已省略\n")
        sb.append('\n')

        sb.append("【悬浮窗】\n")
        val overlay = overlayGranted(ctx)
        // P3-1：旧文案在授权了悬浮窗权限时声称「当前使用全局悬浮窗」，但全局悬浮窗
        // 模式从未实现（实际一律页面内注入），属于误导。现在如实描述。
        sb.append("  注入方式：页面内注入（悬浮球挂在当前 Activity 上，不需要悬浮窗权限）\n")
        if (cfg.float.mode == "overlay") {
            sb.append("  注意：配置里 mode=overlay（仅全局悬浮窗）尚未实现，当前按页面内注入运行\n")
        }
        if (overlay) sb.append("  全局悬浮窗权限：已授权（页面内注入用不到，留着不影响）\n")
        sb.append("  音量键唤出：").append(if (cfg.float.volumeEnabled) "${cfg.float.volumeCount} 连击 / ${cfg.float.volumeWindowMs} 毫秒内" else "已关闭").append('\n')
        sb.append('\n')

        sb.append("【日志输出（无需存储权限）】\n")
        val ext = ctx.getExternalFilesDir(null)
        sb.append("  dex 日志（默认开启）：Android/data/目标包名/files/日志猎手/包名/file/dex日志/日期-时间-应用名-dex.log\n")
        sb.append("  SO 日志（通用设置手动开启）：同级的 SO日志/ 子目录，文件名以 -SO 结尾\n")
        sb.append("  脱壳产出（运行时插入开启时）：同级的 脱壳产出/ 子目录\n")
        sb.append("  以上均为应用专属目录，任何系统版本都不需要存储权限。\n")
        sb.append("  主程序可写目录：").append(ext?.absolutePath ?: "不可用").append('\n')
        sb.append("  下载目录镜像：").append(if (MediaStoreIo.available(ctx)) "可用（无需权限，按 日志猎手/包名/file/dex日志|SO日志 分目录存放）" else "不可用（Android 9 及以下需要存储权限）").append('\n')
        sb.append('\n')

        sb.append("【主程序桥接】\n")
        sb.append("  ").append(bridgeAlive(ctx)).append('\n')
        sb.append("  通信令牌：").append(if (cfg.token.isBlank()) "未生成" else "已生成（${cfg.token.length} 位）").append('\n')
        sb.append("  说明：桥接用于把日志/状态实时推回主程序。以下两种场景桥接**本来就接不通**，\n")
        sb.append("  属预期现象，不代表模块没工作——日志照常写文件、悬浮面板照常刷新：\n")
        sb.append("  · APK 注入版：修改版的包名是目标应用，桥接主体随包名变成 <目标包名>.bridge，\n")
        sb.append("    与主程序的 ${Const.BRIDGE_AUTHORITY} 天然不是同一个，主程序这侧必然连不上；\n")
        sb.append("  · 分身/虚拟容器：容器内存储隔离，主程序的 ContentProvider 对容器内进程不可见。\n")
        sb.append("  这两种场景请直接看目标应用内的悬浮面板，或开「同步到下载目录」后到\n")
        sb.append("  下载/日志猎手/ 里查看日志文件。\n")
        sb.append('\n')

        sb.append("【配置下发优先级】\n")
        sb.append("  四个下行通道按 updatedAt（配置保存时间戳）竞争，**最新者生效**；\n")
        sb.append("  时间戳相同（含都为 0）时主程序配置优先。不存在某个通道恒优先：\n")
        sb.append("  1. 主程序 SharedPreferences（LSPosed 常规可用）\n")
        sb.append("  2. 目标应用本地配置（悬浮窗内保存过；与主程序配置比 updatedAt）\n")
        sb.append("  3. 主程序 ContentProvider 桥接\n")
        sb.append("  4. 下载/日志猎手/配置同步.json（虚拟分身隔离时兜底）\n")
        sb.append("  5. 都读不到时用内置默认配置（fallbackInject 开启即注入）\n")
        sb.append('\n')

        sb.append("【Root 能力】\n")
        sb.append("  检测状态：").append(
            when {
                !RootShell.checked -> "未检测"
                RootShell.available -> "已获取 root（su 可用）"
                RootShell.isRootedLikely() -> "疑似已 Root 但未授权 su"
                else -> "未 Root"
            }
        ).append('\n')
        sb.append("  作用：授权悬浮窗/存储、强制重启应用、把私有目录日志拉回下载目录；\n")
        sb.append("  免 Root 时这些按钮会置灰，其余功能不受影响。\n\n")

        sb.append("【目标进程上报】\n")
        val alive = StatusStore.all(ctx).filter { StatusStore.alive(it.second) }
        if (alive.isEmpty()) {
            sb.append("  当前没有 Hook 进程上报。若目标应用已重启过仍为空，说明模块没有被框架加载。\n")
        } else {
            alive.forEach { (pkg, o) ->
                sb.append("  · ").append(pkg).append("：")
                    .append(o.optInt("classes", 0)).append(" 类 / ")
                    .append(o.optInt("methods", 0)).append(" 方法 / ")
                    .append(o.optLong("total", 0L)).append(" 条")
                    .append(if (o.optBoolean("paused", false)) "（已暂停）" else "（记录中）")
                    .append('\n')
                sb.append("      文件：").append(o.optString("file", "未开启文件输出")).append('\n')
                sb.append("      悬浮窗：").append(o.optString("floatMode", "")).append('\n')
            }
        }
        sb.append('\n')

        sb.append("【设备信息】\n")
        sb.append("  ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        return sb.toString()
    }

    fun openOverlaySettings(ctx: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${ctx.packageName}")
                )
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
            }
        } catch (_: Throwable) {
        }
    }
}
