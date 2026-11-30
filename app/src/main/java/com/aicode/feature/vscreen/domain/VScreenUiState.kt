package com.aicode.feature.vscreen.domain

import android.graphics.Bitmap

/** 虚拟屏对外状态；帧 Bitmap 由 [VScreenRepository] 单独持有，避免 StateFlow 频繁拷贝大图。 */
data class VScreenUiState(
    val active: Boolean = false,
    val displayId: Int = 0,
    val width: Int = 1080,
    val height: Int = 1920,
    val channel: String = VScreenChannel.SHIZUKU.name,
    val message: String = "",
    val packageName: String = "",
    val activity: String = "",
    val focusedText: String = "",
    val frameAvailable: Boolean = false,
    val stopped: Boolean = false
) {
    val isReady: Boolean get() = active && displayId != 0
}

/** 镜像帧缓存：全尺寸帧供截图，缩放帧供悬浮窗预览。 */
class VScreenFrameBuffer {
    @Volatile
    var fullFrame: Bitmap? = null
        private set

    @Volatile
    var previewFrame: Bitmap? = null
        private set

    @Synchronized
    fun setFrames(full: Bitmap?, preview: Bitmap?) {
        // 旧帧可能仍在 Compose 绘制中，不在这里立即回收；释放时统一 clear()。
        fullFrame = full
        previewFrame = preview
    }

    @Synchronized
    fun clear() {
        fullFrame?.recycle()
        previewFrame?.recycle()
        fullFrame = null
        previewFrame = null
    }
}
