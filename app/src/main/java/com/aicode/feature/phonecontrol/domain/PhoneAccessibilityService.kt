package com.aicode.feature.phonecontrol.domain

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aicode.core.util.FileLogger
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * 读屏并模拟点击、滑动、输入的无障碍服务。
 *
 * 快照只缓存不可变的文本、描述、类名和边界；点击前校验快照年龄，避免界面切换后使用旧坐标。
 */
class PhoneAccessibilityService : AccessibilityService() {

    data class ScreenElement(
        val id: Int,
        val role: String,
        val label: String,
        val clickable: Boolean
    )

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
        PhoneScreenSnapshot.rebuildNow(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val evt = event ?: return
        evt.packageName?.toString()?.takeIf { it.isNotBlank() }?.let { foregroundPackage = it }
        when (evt.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> PhoneScreenSnapshot.requestRebuild(this)
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun readScreenElements(): List<ScreenElement> {
        rebuildIfStale()
        return PhoneScreenSnapshot.nodes().mapIndexed { index, node ->
            ScreenElement(
                id = index + 1,
                role = roleOf(node.className, node.editable, node.clickable),
                label = labelOf(node),
                clickable = node.clickable
            )
        }
    }

    suspend fun clickElement(id: Int): Boolean {
        rebuildIfStale()
        val hit = PhoneScreenSnapshot.nodes().getOrNull(id - 1) ?: return false
        if (!hit.clickable) return false
        if (tap(hit.bounds.centerX().toFloat(), hit.bounds.centerY().toFloat())) return true
        return clickNodeById(id)
    }

    suspend fun clickByText(text: String?, contentDescription: String?): Boolean {
        rebuildIfStale()
        val hit = PhoneScreenSnapshot.find(text, contentDescription) ?: return false
        if (tap(hit.bounds.centerX().toFloat(), hit.bounds.centerY().toFloat())) return true
        return clickNodeByText(text, contentDescription)
    }

    private fun clickNodeById(targetId: Int): Boolean {
        val root = rootInActiveWindow ?: return false
        var index = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if ((text.isNotBlank() || desc.isNotBlank() || node.isClickable || node.isEditable) &&
                node.isVisibleToUser
            ) {
                index++
                if (index == targetId && node.isClickable) {
                    return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return false
    }

    private fun clickNodeByText(text: String?, contentDescription: String?): Boolean {
        val query = text?.takeIf { it.isNotBlank() } ?: contentDescription?.takeIf { it.isNotBlank() }
            ?: return false
        val root = rootInActiveWindow ?: return false
        val stack = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val matches = node.text?.toString()?.contains(query, ignoreCase = true) == true ||
                node.contentDescription?.toString()?.contains(query, ignoreCase = true) == true
            if (matches && node.isClickable && node.isVisibleToUser) {
                return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return false
    }

    suspend fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun longPress(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, LONG_PRESS_DURATION_MS)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun typeText(text: String): Boolean {
        val focused = findFocusedNode() ?: return false
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
    }

    fun performGlobal(action: Int): Boolean = performGlobalAction(action)

    fun openApp(packageName: String): Boolean {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(launch)
            true
        } catch (e: Exception) {
            FileLogger.w(TAG, "打开应用失败: $packageName", e)
            false
        }
    }

    private fun rebuildIfStale() {
        if (PhoneScreenSnapshot.isEmpty() ||
            System.currentTimeMillis() - PhoneScreenSnapshot.updatedAt > SNAPSHOT_MAX_AGE_MS
        ) {
            PhoneScreenSnapshot.rebuildNow(this)
        }
    }

    private fun findFocusedNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: findEditable(root)
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            findEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun labelOf(node: PhoneNodeSnapshot): String {
        node.text?.takeIf { it.isNotBlank() }?.let { return it }
        node.contentDescription?.takeIf { it.isNotBlank() }?.let { return it }
        return node.className?.substringAfterLast('.') ?: "控件"
    }

    private fun roleOf(className: String?, editable: Boolean, clickable: Boolean): String {
        val cls = className?.substringAfterLast('.')?.lowercase().orEmpty()
        return when {
            editable -> "输入框"
            clickable -> "按钮"
            else -> cls.ifEmpty { "控件" }
        }
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { continuation ->
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                },
                null
            )
            if (!accepted && continuation.isActive) continuation.resume(false)
        }

    companion object {
        @Volatile
        private var instance: PhoneAccessibilityService? = null

        @Volatile
        var foregroundPackage: String? = null
            private set

        fun current(): PhoneAccessibilityService? = instance
        val isRunning: Boolean get() = instance != null

        private const val TAG = "PhoneAccessibilityService"
        private const val SNAPSHOT_MAX_AGE_MS = 2_000L
        private const val TAP_DURATION_MS = 60L
        private const val LONG_PRESS_DURATION_MS = 700L
        private const val MIN_GESTURE_MS = 100L
        private const val MAX_GESTURE_MS = 3_000L
    }
}
