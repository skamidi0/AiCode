package com.aicode.feature.virtualdisplay.domain

import android.view.Display

/**
 * 资源句柄元数据；纯数据模型，不持有 ImageReader、HandlerThread、VirtualDisplay 或 Bridge 实例。
 *
 * 资源回收层后续只依据本模型描述存在性、生命周期顺序和释放状态；系统对象关闭动作放在资源层实现。
 */
data class VirtualDisplayResourcesHandle(
    val displayId: Int = Display.INVALID_DISPLAY,
    val hasReader: Boolean = false,
    val hasFrameWorker: Boolean = false,
    val hasVirtualDisplay: Boolean = false,
    val hasBridge: Boolean = false,
    val trustedFlagsPresent: Boolean = false,
    val released: Boolean = false,
) {
    val exists: Boolean
        get() = displayId != Display.INVALID_DISPLAY || hasReader || hasFrameWorker || hasVirtualDisplay || hasBridge

    /** 建议关闭顺序：先注销监听/监听器，再关闭 reader，退出帧线程，释放 Display，最后关闭桥接。 */
    fun releaseOrder(): List<ResourceKind> = buildList {
        if (hasReader) add(ResourceKind.READER_LISTENER)
        if (hasReader) add(ResourceKind.IMAGE_READER)
        if (hasFrameWorker) add(ResourceKind.FRAME_WORKER)
        if (hasVirtualDisplay) add(ResourceKind.VIRTUAL_DISPLAY)
        if (hasBridge) add(ResourceKind.BRIDGE)
    }

    fun released(): VirtualDisplayResourcesHandle = copy(released = true)

    enum class ResourceKind {
        READER_LISTENER,
        IMAGE_READER,
        FRAME_WORKER,
        VIRTUAL_DISPLAY,
        BRIDGE,
    }

    companion object {
        val Empty = VirtualDisplayResourcesHandle()
    }
}
