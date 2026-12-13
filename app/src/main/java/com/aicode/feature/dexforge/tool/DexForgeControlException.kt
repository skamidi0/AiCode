package com.aicode.feature.dexforge.tool

/**
 * DEXFORGE 控制面业务错误。拆分到各 Handler 后，控制器统一把它映射为带错误码的 ToolResult.Error。
 */
internal class DexForgeControlException(
    message: String,
    val code: String
) : Exception(message)
