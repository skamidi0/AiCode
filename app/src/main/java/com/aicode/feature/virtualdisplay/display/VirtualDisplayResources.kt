package com.aicode.feature.virtualdisplay.display

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.HandlerThread
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayResourcesHandle
import com.aicode.core.util.FileLogger

/**
 * 持有真实系统资源的虚拟屏句柄：ImageReader、帧线程、进程内 VirtualDisplay 与可选桥接。
 *
 * 本类只负责资源生命周期与关闭顺序；会话状态、路由判断和帧节流仍由 domain 层负责。
 * Root/LSPosed 受信任 Display 桥接在后续版本接入；当前 [bridge] 固定为 null。
 */
class VirtualDisplayResources(
    val displayId: Int,
    val reader: ImageReader?,
    val frameWorker: HandlerThread?,
    val virtualDisplay: VirtualDisplay?,
    val displayListener: DisplayManager.DisplayListener?,
    private val displayManager: DisplayManager?,
    val trustedFlagsPresent: Boolean = false,
    val missingFlags: String = "",
) {
    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    fun handle(): VirtualDisplayResourcesHandle = VirtualDisplayResourcesHandle(
        displayId = displayId,
        hasReader = reader != null,
        hasFrameWorker = frameWorker != null,
        hasVirtualDisplay = virtualDisplay != null,
        hasBridge = false,
        trustedFlagsPresent = trustedFlagsPresent,
        released = closed,
    )

    /** 按监听 → reader → 帧线程 → VirtualDisplay → 桥接顺序回收；单项失败不阻断其余回收。 */
    fun close() {
        if (closed) return
        closed = true
        runCatching { displayListener?.let { listener -> displayManager?.unregisterDisplayListener(listener) } }
            .onFailure { FileLogger.w(TAG, "unregister display listener failed: ${it.javaClass.simpleName}") }
        runCatching { reader?.setOnImageAvailableListener(null, null) }
            .onFailure { FileLogger.w(TAG, "clear image reader listener failed: ${it.javaClass.simpleName}") }
        runCatching { reader?.close() }
            .onFailure { FileLogger.w(TAG, "close image reader failed: ${it.javaClass.simpleName}") }
        runCatching { frameWorker?.quitSafely() }
            .onFailure { FileLogger.w(TAG, "quit frame worker failed: ${it.javaClass.simpleName}") }
        runCatching { virtualDisplay?.release() }
            .onFailure { FileLogger.w(TAG, "release virtual display failed: ${it.javaClass.simpleName}") }

        FileLogger.i(TAG, "virtual display resources closed: displayId=$displayId")
    }

    companion object {
        private const val TAG = "VirtualDisplayRes"

        val Empty = VirtualDisplayResources(
            displayId = android.view.Display.INVALID_DISPLAY,
            reader = null,
            frameWorker = null,
            virtualDisplay = null,
            displayListener = null,
            displayManager = null,
            trustedFlagsPresent = false,
            missingFlags = "",
        )
    }
}
