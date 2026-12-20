package com.aicode.feature.loghunter.data

import android.content.Context
import android.content.pm.PackageManager
import java.io.File

/**
 * 运行环境判定。
 *
 * 关键原则：**有没有跨进程注入通道，决定能不能 Hook；Root 与分身框架只是拿到通道的两种方式。**
 * · 真 Root：装 Magisk + LSPosed，框架直接注入所有进程；
 * · 虚拟分身框架：它自己在自己进程里加载目标 APK，相当于“模拟 Root”拿到跨进程注入能力，免 Root 也能 Hook；
 * · 两者都没有 → 没有注入通道，软件不会有任何效果，必须明确告知而不是假装能用。
 */
data class EnvInfo(
    val root: Boolean = false,
    val xposed: Boolean = false,
    val virtual: Boolean = false,
    val virtualNames: List<String> = emptyList(),
    val channel: String = "",
    val canHook: Boolean = false,
    /** 注入通道三态："alive"=桥接可达已确认 / "unknown"=待用户确认 / "none"=无通道 */
    val state: String = "none",
    val detail: String = ""
)

object Env {

    /** 常见多开 / 双开 / 虚拟框架（含 VA 系、VMOS、平行空间、莲藕等） */
    private val KNOWN = listOf(
        "com.lbe.parallel.intl", "com.lbe.parallel", "com.lbe.doubleagent",
        "com.excelliance.dualaid", "com.excelliance.kxqp", "com.dualspace.dualspace",
        "com.parallel.space.pro", "com.cloneapp.clone", "com.multiple.space",
        "com.anyclone.anyclone", "com.vmos.glb", "com.vmos.virtual", "com.vmos.glbROM",
        "com.xdja.virtualapp", "io.va.exposed", "com.va.exposed", "com.pdk.virtual",
        "com.dual.clone.parallel", "com.appcloner.appcloner", "com.island.mobile",
        "com.oem.clone", "com.sandbox.virtual", "com.virtual.master", "com.mgyun.shua.virtual",
        "com.waxmoon.dual", "com.qihoo.magic", "com.tianya.virtual", "com.feng.dual",
        // 莲藕（VirtualApp 系免 Root 虚拟容器，包名形如 com.itoo.bbox / com.lianou.*）
        "com.itoo.bbox", "com.itoo.box", "com.lianou.bbox", "com.lianou.virtual",
        "com.lianou.magic", "com.bbox.bbox", "top.lianou.bbox"
    )

    private val KEYWORDS = listOf(
        "parallel", "dual", "clone", "virtual", "vmos", "vaexposed", "space", "itoo", "lianou", "bbox",
        "多开", "双开", "分身", "平行", "虚拟", "小号", "莲藕"
    )

    /** 虚拟框架内的克隆进程常见后缀 */
    private val VIRTUAL_SUFFIX = listOf(
        ":puppet", ":virtual", ":clone", ":dual", ":parallel", ":multi", ":x", ":y", ":z",
        ":bg", ":plugin", ":lbe", ":va", ":v", ":client", ":sub", ":clone0", ":clone1", ":space"
    )

    private var cache: EnvInfo? = null

    /** 已有结果就直接返回（避免在主线程重复枚举已装应用） */
    fun peek(): EnvInfo? = cache

    fun isVirtualProcess(processName: String): Boolean {
        val tail = processName.substringAfterLast(':')
        if (tail.isEmpty() || tail == processName) return false
        return VIRTUAL_SUFFIX.any { processName.endsWith(it) } ||
                tail.matches(Regex("^[0-9]+$")) ||
                tail.length <= 3
    }

    fun detectVirtualApps(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val out = LinkedHashSet<String>()
        KNOWN.forEach { pkg ->
            try {
                pm.getPackageInfo(pkg, 0)
                out.add(pkg)
            } catch (_: Throwable) {
            }
        }
        try {
            val list = pm.getInstalledPackages(0)
            list.forEach { info ->
                val appInfo = info.applicationInfo ?: return@forEach
                val name = info.packageName.lowercase()
                val label = try {
                    pm.getApplicationLabel(appInfo).toString()
                } catch (_: Throwable) {
                    ""
                }
                if (KEYWORDS.any { name.contains(it) || label.contains(it) }) {
                    out.add(info.packageName)
                }
            }
        } catch (_: Throwable) {
        }
        return out.toList()
    }

    /** 综合判定（结果会缓存，需要重新检测时调用 refresh） */
    fun detect(ctx: Context): EnvInfo {
        cache?.let { return it }
        val fw = Framework.detect(ctx)
        val root = if (RootShell.checked) RootShell.available else RootShell.isRootedLikely()
        val virtuals = detectVirtualApps(ctx)
        val virtual = virtuals.isNotEmpty()

        // 三态综合：桥接可达 > 框架管理器已装 > 分身框架/已 Root > 无通道
        val state = when {
            fw.state == FrameworkState.ALIVE -> "alive"
            fw.state == FrameworkState.UNKNOWN -> "unknown"
            virtual || root -> "unknown"
            else -> "none"
        }
        val info = when (state) {
            "alive" -> EnvInfo(
                root = root, xposed = true, virtual = virtual, virtualNames = virtuals,
                channel = if (virtual) "虚拟分身通道（免 Root 跨进程 Hook）"
                else if (root) "真 Root 通道（框架注入）"
                else "框架注入通道",
                canHook = true, state = state,
                detail = fw.detail
            )
            "unknown" -> EnvInfo(
                root = root, xposed = true, virtual = virtual, virtualNames = virtuals,
                channel = if (virtual) "虚拟分身通道（待确认）"
                else if (root) "真 Root 通道（待确认）"
                else "框架注入通道（待确认）",
                canHook = true, state = state,
                detail = fw.detail + "\n\n通道未最终确认：按上面步骤操作后重启目标应用，状态会更新为「通道可用」。"
            )
            else -> EnvInfo(
                root = root, xposed = false, virtual = virtual, virtualNames = virtuals,
                channel = "无注入通道",
                canHook = false, state = state,
                detail = fw.detail
            )
        }
        cache = info
        return info
    }

    fun refresh(ctx: Context): EnvInfo {
        cache = null
        RootShell.checked = false
        return detect(ctx)
    }

    /** 在 Hook 进程内判断自己是不是跑在分身/克隆进程里 */
    fun selfInVirtual(): Boolean {
        return try {
            val maps = File("/proc/self/maps").readText()
            maps.contains("virtual", true) || maps.contains("lbe", true) ||
                    maps.contains("lspatch", true) || maps.contains("va++", true)
        } catch (_: Throwable) {
            false
        }
    }

    fun pkgInstalled(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES)
        true
    } catch (_: Throwable) {
        false
    }
}
