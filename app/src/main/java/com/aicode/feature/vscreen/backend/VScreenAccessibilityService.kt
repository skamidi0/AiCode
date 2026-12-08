package com.aicode.feature.vscreen.backend

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 虚拟屏（副屏）专用无障碍服务。
 *
 * 与主屏的 [com.aicode.feature.phonecontrol.domain.PhoneAccessibilityService] 相互独立：
 * 本服务只读取副屏窗口节点树、并向焦点可编辑节点写入文本；
 * 不注册任何手势派发（`dispatchGesture`）、不开启触摸探索，也不复用主屏的点击 / 滑动逻辑。
 *
 * 节点生命周期：[rootNodesForDisplay] 返回的 root [AccessibilityNodeInfo] 由调用方在遍历结束后
 * 回收；快照类 [VScreenNodeReader] 只拷贝文本、描述、类名、边界等不可变数据，不长期持有 NodeInfo。
 */
class VScreenAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runCatching {
            serviceInfo = serviceInfo.apply {
                flags = flags or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * 按 [displayId] 收集目标副屏所有窗口的 root 节点。
     *
     * - [Display.DEFAULT_DISPLAY]（及主屏 displayId <= 0）直接返回空列表；
     * - 从 [windowsOnAllDisplays] 取目标 displayId 的窗口；
     * - 跳过 TYPE_ACCESSIBILITY_OVERLAY 覆盖层窗口；
     * - 校验 `window.displayId == displayId`（反射 `getOrDefault` 兜底；部分 ROM 字段不可读时回退到目标 displayId）；
     * - 跳过本应用自身包名的窗口，避免读到自己的悬浮窗 / 设置页；
     * - root 为 null 的窗口跳过。
     *
     * @return 目标副屏各窗口的 root 节点；未连接、无窗口或被全部过滤时为空列表。
     */
    fun rootNodesForDisplay(displayId: Int): List<AccessibilityNodeInfo> {
        if (displayId <= Display.DEFAULT_DISPLAY) return emptyList()
        val ownPackage = runCatching { applicationContext.packageName }.getOrDefault("")
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            val windows = windowsOnAllDisplays[displayId] ?: return emptyList()
            for (window in windows) {
                if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val windowDisplayId = runCatching { window.displayId }.getOrDefault(displayId)
                if (windowDisplayId <= Display.DEFAULT_DISPLAY || windowDisplayId != displayId) continue
                val root = window.root ?: continue
                val rootPackage = root.packageName?.toString().orEmpty()
                if (ownPackage.isNotBlank() && rootPackage == ownPackage) continue
                out.add(root)
            }
        } catch (_: Throwable) {
            // 节点树读取失败时不抛出，交由上层按空列表 / 未就绪处理。
        }
        return out
    }

    /**
     * 在目标副屏窗口内查找可编辑且已获得焦点的节点；找不到返回 null。
     *
     * 优先输入焦点（[AccessibilityNodeInfo.FOCUS_INPUT]），其次无障碍焦点
     * （[AccessibilityNodeInfo.FOCUS_ACCESSIBILITY]）；两者都没有时退化为 BFS 找首个可编辑节点。
     */
    internal fun findEditableFocusedNode(displayId: Int): AccessibilityNodeInfo? {
        val roots = rootNodesForDisplay(displayId)
        for (root in roots) {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }?.let { return it }
            root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.takeIf { it.isEditable }?.let { return it }
        }
        for (root in roots) {
            findEditableNode(root)?.let { return it }
        }
        return null
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            findEditableNode(node.getChild(i))?.let { return it }
        }
        return null
    }

    /**
     * 向目标节点写入文本；[replace] 为 true 时先全选已有文本，再下发 SET_TEXT。
     * performAction 的原始结果（true / false）原样返回。
     */
    internal fun performSetText(node: AccessibilityNodeInfo, text: String, replace: Boolean): Boolean {
        if (replace) {
            val existing = node.text?.toString()
            val selectionArgs = Bundle().apply {
                putInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                    0
                )
                putInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                    existing?.length ?: 0
                )
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    companion object {
        /** 当前已绑定的服务实例；未连接为 null。读取器 [VScreenNodeReader] 据此判断就绪状态。 */
        @Volatile
        var instance: VScreenAccessibilityService? = null
            private set

        /** `enabled_accessibility_services` 中使用的服务标识；与主屏 [A11yKeeper] 的格式保持一致。 */
        fun serviceId(packageName: String): String =
            "$packageName/${VScreenAccessibilityService::class.java.name}"
    }
}
