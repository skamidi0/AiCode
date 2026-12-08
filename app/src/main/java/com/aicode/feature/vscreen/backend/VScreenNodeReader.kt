package com.aicode.feature.vscreen.backend

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 副屏无障碍节点的不可变快照；只拷贝文本、描述、角色、边界与包名，不持有 [AccessibilityNodeInfo]。
 *
 * @property nodeId 一次读取内稳定序号（`n1`、`n2`…），保证同一次遍历不重复；跨次读取可复用。
 * @property role 由类名 + 可编辑 / 可点击推导：`edittext` / `button` / `image` / `text` / `view`。
 * @property label 优先 `text`，缺失时取 `contentDescription`；两者都为空时为空字符串。
 * @property bounds 屏幕坐标系 `[left, top, right, bottom]`；取不到边界时为 null。
 * @property editable 是否可编辑（输入框）。
 * @property clickable 是否可点击。
 * @property packageName 节点所属包名；系统 / 无法读取时为 null。
 */
data class VScreenNodeSnapshot(
    val nodeId: String,
    val role: String,
    val label: String,
    val bounds: IntArray?,
    val editable: Boolean,
    val clickable: Boolean,
    val packageName: String?
)

/**
 * 副屏无障碍桥接单例：向上层网关屏蔽服务实例细节，只暴露就绪判断、节点读取与定向文本写入。
 *
 * 错误码约定（映射在网关 / 工具层完成，本类不返回 [BackendResult]）：
 * - 服务未连接时 [readNodes] 返回空列表、[setTextOnEditable] 返回 false；
 * - 上层据 [isReady] 把该状态映射为 [BackendResult.CODE_A11Y_NOT_READY]（`A11Y_NOT_READY`）。
 */
object VScreenNodeReader {

    /** 服务实例是否已绑定；false 表示副屏无障碍尚未启用 / 授权。 */
    fun isReady(): Boolean = VScreenAccessibilityService.instance != null

    /**
     * 读取目标副屏 [displayId] 上的可见交互节点快照。
     *
     * 服务未连接返回空列表；主屏（`displayId <= 0`）由服务侧直接过滤为空。
     */
    fun readNodes(displayId: Int): List<VScreenNodeSnapshot> {
        val service = VScreenAccessibilityService.instance ?: return emptyList()
        val roots = service.rootNodesForDisplay(displayId)
        if (roots.isEmpty()) return emptyList()

        val snapshots = ArrayList<VScreenNodeSnapshot>()
        // Pair: 节点 + 是否为窗口 root（root 遍历结束后统一回收，其余节点出队即回收）。
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Boolean>>()
        roots.forEach { queue.addLast(it to true) }
        var index = 0

        while (queue.isNotEmpty()) {
            val (node, isRoot) = queue.removeFirst()
            val text = node.text?.toString()?.takeIf { it.isNotBlank() }
            val desc = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            val clickable = node.isClickable
            val editable = node.isEditable

            if (node.isVisibleToUser && (text != null || desc != null || clickable || editable)) {
                index++
                val rect = Rect()
                node.getBoundsInScreen(rect)
                snapshots.add(
                    VScreenNodeSnapshot(
                        nodeId = "n$index",
                        role = roleOf(node.className?.toString(), editable, clickable),
                        label = text ?: desc ?: "",
                        bounds = intArrayOf(rect.left, rect.top, rect.right, rect.bottom),
                        editable = editable,
                        clickable = clickable,
                        packageName = node.packageName?.toString()
                    )
                )
            }

            val children = (0 until node.childCount).mapNotNull { node.getChild(it) }
            children.forEach { queue.addLast(it to false) }
            if (!isRoot) node.recycle()
        }

        roots.forEach { it.recycle() }
        return snapshots
    }

    /**
     * 向目标副屏当前焦点可编辑节点写入文本。
     *
     * @param replace true 时先全选既有文本再 SET_TEXT；false 时直接覆盖写入。
     * @return performAction 原始结果；服务未连接、无匹配可编辑节点或动作被系统拒绝时返回 false。
     */
    fun setTextOnEditable(displayId: Int, text: String, replace: Boolean): Boolean {
        val service = VScreenAccessibilityService.instance ?: return false
        val node = service.findEditableFocusedNode(displayId) ?: return false
        return service.performSetText(node, text, replace)
    }

    /** 类名 + 能力标志推导角色；无对应类名时回退 `view`。 */
    private fun roleOf(className: String?, editable: Boolean, clickable: Boolean): String {
        val cls = className?.substringAfterLast('.')?.lowercase().orEmpty()
        return when {
            editable -> "edittext"
            cls.contains("button") -> "button"
            cls.contains("image") -> "image"
            cls.contains("text") -> "text"
            clickable -> "button"
            else -> "view"
        }
    }
}
