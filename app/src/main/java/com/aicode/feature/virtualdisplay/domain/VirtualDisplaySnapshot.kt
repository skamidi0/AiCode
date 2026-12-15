package com.aicode.feature.virtualdisplay.domain

import android.view.Display
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap

/**
 * 虚拟屏实时快照，供设置页预览卡片、Agent 悬浮窗和后续接管逻辑共享订阅。
 *
 * [frame] 是已缩放的预览帧；原始 Bitmap 由控制器单独持有，避免跨快照长期引用 Native 内存。
 */
@Immutable
data class VirtualDisplaySnapshot(
    val active: Boolean = false,
    val displayId: Int = Display.DEFAULT_DISPLAY,
    val width: Int = 1080,
    val height: Int = 2400,
    val appName: String = "",
    val packageName: String = "",
    /** 用户已在预览画布开启手动触控接管。 */
    val userControlling: Boolean = false,
    /** 正在把任务移交回物理主屏。 */
    val materializingToMain: Boolean = false,
    /** 当前会话是否已绑定真实系统 Display；普通 API 创建的 Display 不等同受信任后台隔离屏。 */
    val backendBound: Boolean = false,
    /** 当前授权通道：root / shizuku / lsposed / 空；状态展示用，不等同受信任标志已满足。 */
    val privilegeChannel: String = "",
    /** 运行时是否具备受信任后台 Display 所需标志；普通应用创建的 Display 通常为 false。 */
    val trustedFlagsPresent: Boolean = false,
    /** 缺失的运行时 Display 标志说明；为空表示未检查或无缺口。 */
    val missingDisplayFlags: String = "",
    val frame: ImageBitmap? = null,
    val frameSequence: Long = 0L,
    val touchEffect: VirtualTouchEffect? = null,
    /** 当前后端不可用或会话失效时的可读原因。 */
    val unavailableReason: String? = null,
) {
    val aspectRatio: Float
        get() = if (width > 0 && height > 0) {
            (width.toFloat() / height.toFloat()).coerceIn(0.38f, 0.75f)
        } else {
            9f / 19.5f
        }

    companion object {
        val Inactive = VirtualDisplaySnapshot()
    }
}
