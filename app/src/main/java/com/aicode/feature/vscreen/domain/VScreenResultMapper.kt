package com.aicode.feature.vscreen.domain

import com.aicode.feature.vscreen.backend.BackendResult

/**
 * 后端字符串错误码 → domain 稳定错误码映射（纯函数，可单测）。
 *
 * 后端结果码见 [BackendResult]；未识别的码归入 [VScreenErrorCode.UNKNOWN]，
 * 不在映射层猜测业务原因。
 */
object VScreenResultMapper {

    fun map(backendCode: String?): VScreenErrorCode = when (backendCode) {
        BackendResult.CODE_OK -> VScreenErrorCode.UNKNOWN // 成功路径不应调用本映射；保留兜底
        BackendResult.CODE_CAPABILITY_UNAVAILABLE -> VScreenErrorCode.CAPABILITY_UNAVAILABLE
        BackendResult.CODE_SESSION_INACTIVE -> VScreenErrorCode.SESSION_INACTIVE
        BackendResult.CODE_GENERATION_EXPIRED -> VScreenErrorCode.GENERATION_EXPIRED
        BackendResult.CODE_LAUNCHED_ON_MAIN_DISPLAY -> VScreenErrorCode.LAUNCHED_ON_MAIN_DISPLAY
        BackendResult.CODE_DISPLAY_REJECTED -> VScreenErrorCode.DISPLAY_REJECTED
        BackendResult.CODE_TRUSTED_DISPLAY_DENIED -> VScreenErrorCode.TRUSTED_DISPLAY_DENIED
        BackendResult.CODE_UNAVAILABLE -> VScreenErrorCode.BACKEND_UNAVAILABLE
        else -> VScreenErrorCode.UNKNOWN
    }
}
