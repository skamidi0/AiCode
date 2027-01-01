package com.aicode.feature.smali.domain.axml

/**
 * 二期二进制 AXML 字符串/属性值编辑的稳定错误码。
 *
 * 共享错误（[NO_MATCH] / [AMBIGUOUS_MATCH] / [PATH_ESCAPE] / [TIMEOUT] / [CANCELLED] 等）
 * 与一期 `SmaliErrorCode` 使用完全相同的字符串值，便于 Agent 侧统一处理；
 * AXML 专属错误以 `AXML_*` / `NOT_SUPPORTED` 前缀新增。
 *
 * 任何失败都不得产出半截 APK，也不得把 outputApk 伪造成成功；
 * 机器可读 details 由异常 `details` / 工具错误载荷的 `details` 字段透传。
 */
object AxmlErrorCode {
    // ---- 输入容器 / 条目 ----
    const val APK_NOT_FOUND = "APK_NOT_FOUND"
    const val APK_READ_FAILED = "APK_READ_FAILED"
    const val UNSUPPORTED_INPUT = "UNSUPPORTED_INPUT"
    const val AXML_ENTRY_NOT_FOUND = "AXML_ENTRY_NOT_FOUND"
    const val AXML_ENTRY_UNSUPPORTED = "AXML_ENTRY_UNSUPPORTED"
    const val AXML_NOT_BINARY = "AXML_NOT_BINARY"
    const val AXML_CORRUPT = "AXML_CORRUPT"

    // ---- 定位 / 匹配 ----
    const val NO_MATCH = "NO_MATCH"
    const val AMBIGUOUS_MATCH = "AMBIGUOUS_MATCH"
    const val NODE_NOT_FOUND = "NODE_NOT_FOUND"
    const val ATTRIBUTE_NOT_FOUND = "ATTRIBUTE_NOT_FOUND"

    // ---- 编辑边界（新增能力明确不支持）----
    const val NOT_SUPPORTED = "NOT_SUPPORTED"

    // ---- 打包 / 签名 / 导出 / 取消（与一期同值）----
    const val REPACK_FAILED = "REPACK_FAILED"
    const val SIGN_FAILED = "SIGN_FAILED"
    const val SIGN_VERIFY_FAILED = "SIGN_VERIFY_FAILED"
    const val ALIGN_FAILED = "ALIGN_FAILED"
    const val EXPORT_FAILED = "EXPORT_FAILED"
    const val PATH_ESCAPE = "PATH_ESCAPE"
    const val URI_FORBIDDEN = "URI_FORBIDDEN"
    const val CANCELLED = "CANCELLED"
    const val TIMEOUT = "TIMEOUT"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
    const val BAD_ARGS = "BAD_ARGS"
    const val INTERNAL_ERROR = "INTERNAL_ERROR"

    /** 面向模型/用户的中文建议；[reason] 为机器可读细分原因（见 details.reason）。 */
    fun suggestion(code: String, reason: String? = null): String = when (code) {
        APK_NOT_FOUND -> "APK 不存在或当前应用无权读取。请通过系统文件选择器（SAF）选择文件，或把 APK 复制到应用工作区后重试。"
        APK_READ_FAILED -> "文件不是有效 ZIP/APK 或已损坏，请重新导出/下载后再试。"
        UNSUPPORTED_INPUT -> "该输入属于二期明确不支持的容器形态（如 AAB、split、compact dex）。请选择单个 base APK；AAB/split 合并、native so 与 resources.arsc 编辑不在本期范围。"
        AXML_ENTRY_NOT_FOUND -> "APK 中不存在指定的 XML 条目。请先用 action=inspect 不带 entry 列出可编辑条目（默认 AndroidManifest.xml，也支持 res/**/*.xml）。"
        AXML_ENTRY_UNSUPPORTED -> "仅支持 AndroidManifest.xml 与 res/**/*.xml 下的二进制 AXML；resources.arsc、其它路径或非 .xml 条目不能作为本期编辑目标。"
        AXML_NOT_BINARY -> "目标条目不是二进制 AXML（可能是纯文本 XML、已损坏或被压缩成其它格式）。本期只编辑编译后的二进制 AXML 字符串池值；纯文本 XML 请改用源码工程修改。"
        AXML_CORRUPT -> "二进制 AXML 结构损坏或被截断（chunk 长度/字符串池偏移越界等），已拒绝修改且未产出 APK。请使用未被二次处理的原始 APK 重试。"
        NO_MATCH -> "没有找到匹配的字符串值。请先用 inspect 查看节点路径、属性名、字符串索引与当前值；注意字符串是精确匹配，且仅统计可编辑的属性值/文本。"
        AMBIGUOUS_MATCH -> "匹配到多处且定位信息不足，已中止且未产出 APK。请补充 nodePath + attrName/attrIndex，或直接使用 stringIndex 精确定位。"
        NODE_NOT_FOUND -> "按 nodePath 未找到对应节点。请先用 inspect 复制规范路径（形如 manifest/application/activity[1]，方括号为同名兄弟序号）。"
        ATTRIBUTE_NOT_FOUND -> "该节点上没有指定属性。请用 inspect 查看该节点的 attrIndex/属性名（含命名空间前缀）后重试。"
        NOT_SUPPORTED -> when (reason) {
            "non_string_typed_value" -> "目标属性不是字符串类型（整数/布尔/引用/维度等）。本期只能修改已有字符串池中的文本值；把数值或资源引用改成字符串会改变类型与资源 ID 语义，明确不支持。"
            "structural_string" -> "该字符串是元素名、属性名、命名空间或框架资源名（resource map 映射），修改会改变节点结构/资源 ID 解析，本期明确不支持；仅允许修改属性值与文本。"
            "add_string_index" -> "新增字符串池索引/字符串属于结构变更，本期不支持；只能替换已有字符串池条目的值。"
            "add_node_or_attribute" -> "新增节点或属性会改变 XML 结构与资源 ID，本期不支持；只能修改既有属性值/文本。"
            "add_resource_file" -> "新增资源文件或新增 res/**/*.xml 条目会改变 ZIP 与资源表，本期不支持；只能替换 APK 内已存在的 AXML 条目。"
            "resources_arsc" -> "resources.arsc 编辑（资源 ID、配置、字符串资源重映射）不在本期范围；本期只改 AXML 字符串池中的值。"
            "resource_reference_remap" -> "主题/资源引用重映射（@id/资源 ID 改写）会影响 resources.arsc 与节点语义，本期明确不支持。"
            "unsupported_entry" -> "该条目类型不支持编辑。"
            else -> "该修改属于本期明确不支持的结构/语义变更；仅允许在不改变字符串池结构、资源 ID 与节点结构的前提下替换已有字符串值。"
        }
        REPACK_FAILED -> "重打包失败（读取原 APK 条目或写入新 ZIP 时出错）；未产出 APK。"
        SIGN_FAILED -> "签名失败（本机密钥或 apksig 异常）；未产出 APK。"
        SIGN_VERIFY_FAILED -> "签名后自检未通过（v1/v2 均无法验证或产物被篡改）；未产出 APK。"
        ALIGN_FAILED -> "ZIP 对齐打包失败；未产出 APK。"
        EXPORT_FAILED -> "导出到 Downloads/分享目录失败；私有工作目录中的产物可能仍存在，可重试导出或通过 FileProvider 分享。"
        PATH_ESCAPE -> "路径越界：拒绝 ..、绝对路径、反斜杠/盘符逃逸或工作/导出根目录之外的文件操作。请使用文件选择器授权，或把文件放入应用工作区。"
        URI_FORBIDDEN -> "content:// 授权被拒绝或该 Provider 不允许读取。请重新通过系统文件选择器选择，或复制到工作区后再传路径。"
        CANCELLED -> "任务已被取消，临时文件已清理，原 APK 备份保留。"
        TIMEOUT -> "超过等待时间仍未完成，已取消并清理临时产物。可增大 timeoutMs 或在更小的 APK 上重试。"
        PERMISSION_DENIED -> "当前应用无权读取该文件。请通过 SAF 选择器授权，或复制到应用私有目录/工作区。"
        BAD_ARGS -> "参数不合法：请检查 action、apk、entry、nodePath/attrName/attrIndex/stringIndex/oldValue/newValue 等字段是否符合契约。"
        else -> "内部错误，请重试；如持续失败请保留日志与原 APK 备份反馈。"
    }
}
