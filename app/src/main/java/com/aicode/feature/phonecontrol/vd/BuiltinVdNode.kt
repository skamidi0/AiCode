package com.aicode.feature.phonecontrol.vd

import android.graphics.Rect

/** 后台虚拟屏节点的不可变快照，字段只保留 PoC 定位和核对所需信息。 */
data class BuiltinVdNode(
    val displayId: Int,
    val packageName: String?,
    val text: String?,
    val contentDescription: String?,
    val className: String?,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean
)
