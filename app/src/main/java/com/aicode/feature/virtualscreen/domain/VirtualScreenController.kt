package com.aicode.feature.virtualscreen.domain

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.aicode.core.util.FileLogger
import com.aicode.feature.virtualscreen.overlay.VirtualScreenOverlayService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 虚拟屏与 AI 悬浮窗的运行时控制器。
 *
 * 本类只负责生命周期、状态流转和悬浮窗服务启停；具体 shell 操作由 AI 工具通过
 * Shizuku / Root 通道执行。虚拟屏隔离的是画面和焦点，不隔离系统设置、安装卸载等真实副作用。
 */
@Singleton
class VirtualScreenController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: VirtualScreenSettingsRepository
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var virtualDisplay: VirtualDisplay? = null

    val state: VirtualScreenSettings get() = settingsRepository.current()

    fun setEnabled(enabled: Boolean) {
        settingsRepository.update { it.copy(enabled = enabled, stopRequested = false) }
        if (enabled) {
            ensureDisplay()
            startOverlayService()
        } else {
            releaseDisplay()
            stopOverlayService()
        }
    }

    fun showOverlay() {
        settingsRepository.update { it.copy(minimized = false, edgeHidden = false) }
        startOverlayService()
    }

    fun hideOverlay() {
        settingsRepository.update { it.copy(minimized = true, edgeHidden = false) }
        stopOverlayService()
    }

    fun setShizukuChannel(enabled: Boolean) {
        settingsRepository.update { it.copy(shizukuChannel = enabled) }
    }

    fun setRootChannel(enabled: Boolean) {
        settingsRepository.update { it.copy(rootChannel = enabled) }
    }

    fun setSize(widthDp: Int, heightDp: Int) {
        settingsRepository.update {
            it.copy(
                widthDp = widthDp.coerceIn(VirtualScreenSettingsRepository.MIN_WIDTH_DP, VirtualScreenSettingsRepository.MAX_WIDTH_DP),
                heightDp = heightDp.coerceIn(VirtualScreenSettingsRepository.MIN_HEIGHT_DP, VirtualScreenSettingsRepository.MAX_HEIGHT_DP)
            )
        }
    }

    fun setPosition(x: Int, y: Int) {
        settingsRepository.update { it.copy(overlayX = x, overlayY = y) }
    }

    fun setMinimized(minimized: Boolean) {
        settingsRepository.update { it.copy(minimized = minimized, edgeHidden = false) }
    }

    fun setEdgeHidden(hidden: Boolean) {
        settingsRepository.update { it.copy(edgeHidden = hidden, minimized = false) }
    }

    fun reportAction(label: String, detail: String = "") {
        settingsRepository.update { it.copy(lastAction = label, lastDetail = detail.take(MAX_DETAIL_LENGTH)) }
    }

    fun requestStop() {
        settingsRepository.update { it.copy(stopRequested = true, lastAction = "已请求终止", lastDetail = "AI 操作将在下一个安全检查点停止") }
    }

    fun clearStop() {
        settingsRepository.update { it.copy(stopRequested = false) }
    }

    fun ensureDisplay() {
        val existing = virtualDisplay
        if (existing != null && existing.display.isValid) {
            settingsRepository.update { it.copy(displayId = existing.display.displayId) }
            return
        }
        releaseDisplay()

        val metrics = context.resources.displayMetrics
        val width = settingsRepository.current().widthDp.coerceAtMost(metrics.widthPixels.coerceAtLeast(320))
        val height = settingsRepository.current().heightDp.coerceAtMost(metrics.heightPixels.coerceAtLeast(480))
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION

        runCatching {
            val manager = context.getSystemService(DisplayManager::class.java)
            virtualDisplay = manager?.createVirtualDisplay(
                "AiCode-VirtualScreen",
                width,
                height,
                metrics.densityDpi,
                null,
                flags,
                object : VirtualDisplay.Callback() {
                    override fun onDisplayRemoved(display: VirtualDisplay) {
                        FileLogger.i(TAG, "virtual display removed: ${display.displayId}")
                    }
                },
                mainHandler
            )
            val display = virtualDisplay?.display
            if (display != null) {
                settingsRepository.update { it.copy(displayId = display.displayId) }
            } else {
                FileLogger.w(TAG, "virtual display was not created")
            }
        }.onFailure {
            FileLogger.e(TAG, "create virtual display failed", it)
            settingsRepository.update { it.copy(displayId = -1) }
        }
    }

    fun releaseDisplay() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        settingsRepository.update { it.copy(displayId = -1) }
    }

    private fun startOverlayService() {
        val intent = Intent(context, VirtualScreenOverlayService::class.java)
        ContextCompat.startForegroundService(context, intent)
    }

    private fun stopOverlayService() {
        val intent = Intent(context, VirtualScreenOverlayService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        context.startService(intent)
    }

    companion object {
        private const val TAG = "VirtualScreenController"
        private const val MAX_DETAIL_LENGTH = 500
        const val ACTION_STOP_SERVICE = "com.aicode.virtualscreen.action.STOP"
    }
}
