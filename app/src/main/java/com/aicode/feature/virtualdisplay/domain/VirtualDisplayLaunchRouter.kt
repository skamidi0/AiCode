package com.aicode.feature.virtualdisplay.domain

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.virtualdisplay.bridge.PrivilegedDisplayBridge
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 后台虚拟屏启动路由：解析物理屏尺寸、准备 ImageReader Surface，并判断特权通道。
 *
 * 本类不直接反射创建受信任 Display；Display 创建委托 [PrivilegedDisplayBridge] 在 Root / Shizuku
 * 特权子进程内完成。返回的尺寸、密度和 Surface 交给后续会话控制器，避免 UI 层再重复读取系统服务。
 */
@Singleton
class VirtualDisplayLaunchRouter @Inject constructor(
    private val privilegeStatus: VirtualDisplayPrivilegeStatus,
    private val shizukuManager: ShizukuManager,
    @param:ApplicationContext private val context: Context,
    private val bridge: PrivilegedDisplayBridge,
) {
    data class DisplayGeometry(
        val width: Int,
        val height: Int,
        val densityDpi: Int,
    )

    data class ChannelDecision(
        val channel: String,
        val ready: Boolean,
        val detail: String,
    )

    fun geometry(context: Context): DisplayGeometry {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val metrics = context.resources.displayMetrics
        val rawSize = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager?.currentWindowMetrics?.bounds?.let { Point(it.width(), it.height()) }
        } else {
            @Suppress("DEPRECATION")
            Point().also { windowManager?.defaultDisplay?.getRealSize(it) }
        }
        val width = (rawSize?.x ?: metrics.widthPixels).coerceAtLeast(MIN_SIDE)
        val height = (rawSize?.y ?: metrics.heightPixels).coerceAtLeast(MIN_SIDE)
        return DisplayGeometry(
            width = width,
            height = height,
            densityDpi = metrics.densityDpi.coerceAtLeast(120),
        )
    }

    /** 三通道判定：Root uid 0、Shizuku shell uid 2000、LSPosed system_server 模块加载。 */
    suspend fun decideChannel(): ChannelDecision {
        val summary = privilegeStatus.describe()
        return when {
            summary.rootReady -> ChannelDecision("root", ready = true, detail = summary.rootDetail.ifBlank { "Root uid 0" })
            summary.shizukuReady -> ChannelDecision("shizuku", ready = true, detail = "Shizuku shell uid 2000")
            summary.lsposedModuleLoaded -> ChannelDecision("lsposed", ready = true, detail = "LSPosed 模块已加载，等待 system_server Hook 后端")
            else -> ChannelDecision(
                "none",
                ready = false,
                detail = "Root=${summary.rootDetail.ifBlank { "未获得 Root" }}；Shizuku=${summary.shizukuDetail}；LSPosed=${if (summary.lsposedModuleLoaded) "已加载" else "未加载"}"
            )
        }
    }

    /** 特权 Surface Provider 的完整 authority（app 侧拼 applicationId，子进程按此查找）。 */
    fun bridgeAuthority(): String = "${context.packageName}.virtualdisplay"

    /** 委托特权桥接建立 Display 会话；普通应用通道不在此方法覆盖范围内。 */
    fun acquireBridge(
        channel: String,
        geometry: DisplayGeometry,
        surfaceToken: String
    ): PrivilegedDisplayBridge.BridgeSession? = bridge.acquire(
        channel = channel,
        width = geometry.width,
        height = geometry.height,
        densityDpi = geometry.densityDpi,
        surfaceToken = surfaceToken,
        authority = bridgeAuthority()
    )

    fun displayManager(context: Context): DisplayManager? =
        context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    fun validDisplay(manager: DisplayManager, displayId: Int): Display? =
        runCatching { manager.getDisplay(displayId) }.getOrNull()?.takeIf { it.isValid }

    fun requiredFlagsPresent(display: Display): Boolean =
        VirtualDisplayRoutingPolicy.hasRequiredDisplayFlags(display.flags)

    fun missingFlags(display: Display): String =
        VirtualDisplayRoutingPolicy.missingDisplayFlagsDescription(display.flags)

    fun launchIntent(context: Context, packageName: String): Intent? =
        runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
        }.getOrNull()

    companion object {
        private const val MIN_SIDE = 320

        /** Root/Shizuku 命令超时；受信任 Display 桥接命令不得无限等待。 */
        const val PRIVILEGE_COMMAND_TIMEOUT_MS = 20_000L

        fun createFrameThread(name: String): HandlerThread = HandlerThread(name)
    }
}
