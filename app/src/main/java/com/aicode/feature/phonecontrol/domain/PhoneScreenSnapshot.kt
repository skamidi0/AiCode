package com.aicode.feature.phonecontrol.domain

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import com.aicode.core.util.FileLogger
import java.util.concurrent.atomic.AtomicBoolean

/** 快照只保存定位所需的不可变字段，不跨线程持有 [AccessibilityNodeInfo]。 */
data class PhoneNodeSnapshot(
    val text: String?,
    val contentDescription: String?,
    val className: String?,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean
) {
    fun matches(query: String): Boolean =
        text?.contains(query, ignoreCase = true) == true ||
            contentDescription?.contains(query, ignoreCase = true) == true
}

object PhoneScreenSnapshot {
    @Volatile
    private var nodes: List<PhoneNodeSnapshot> = emptyList()

    @Volatile
    var packageName: String? = null
        private set

    @Volatile
    var updatedAt: Long = 0L
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val pending = AtomicBoolean(false)
    private var lastRebuild = 0L

    fun nodes(): List<PhoneNodeSnapshot> = nodes
    fun isEmpty(): Boolean = nodes.isEmpty()

    fun requestRebuild(service: AccessibilityService) {
        val now = System.currentTimeMillis()
        if (now - lastRebuild < REBUILD_INTERVAL_MS) return
        if (!pending.compareAndSet(false, true)) return
        handler.postDelayed({
            pending.set(false)
            rebuild(service)
        }, REBUILD_INTERVAL_MS)
    }

    fun rebuildNow(service: AccessibilityService) {
        rebuild(service)
    }

    private fun rebuild(service: AccessibilityService) {
        val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return
        val collected = ArrayList<PhoneNodeSnapshot>(128)
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(root to 0)
        var visited = 0
        try {
            while (stack.isNotEmpty() && visited < MAX_NODES) {
                val (node, depth) = stack.removeLast()
                visited++
                val text = node.text?.toString()?.take(MAX_TEXT_LENGTH)
                val desc = node.contentDescription?.toString()?.take(MAX_TEXT_LENGTH)
                val clickable = node.isClickable
                val editable = node.isEditable
                if ((!text.isNullOrBlank() || !desc.isNullOrBlank() || clickable || editable) &&
                    node.isVisibleToUser
                ) {
                    val bounds = Rect().also { node.getBoundsInScreen(it) }
                    if (!bounds.isEmpty) {
                        collected.add(
                            PhoneNodeSnapshot(
                                text = text,
                                contentDescription = desc,
                                className = node.className?.toString(),
                                bounds = bounds,
                                clickable = clickable,
                                editable = editable
                            )
                        )
                    }
                }
                if (depth < MAX_DEPTH) {
                    for (i in node.childCount - 1 downTo 0) {
                        node.getChild(i)?.let { stack.add(it to depth + 1) }
                    }
                }
            }
            nodes = collected
            packageName = root.packageName?.toString()
            updatedAt = System.currentTimeMillis()
        } catch (e: Exception) {
            FileLogger.w(TAG, "重建界面快照失败", e)
        } finally {
            runCatching { root.recycle() }
        }
    }

    fun find(query: String): PhoneNodeSnapshot? {
        val current = nodes
        current.firstOrNull {
            it.text.equals(query, ignoreCase = true) ||
                it.contentDescription.equals(query, ignoreCase = true)
        }?.let { return it }
        return current.firstOrNull { it.matches(query) }
    }

    fun find(text: String?, contentDescription: String?): PhoneNodeSnapshot? {
        val query = text?.takeIf { it.isNotBlank() } ?: contentDescription?.takeIf { it.isNotBlank() }
        return query?.let { find(it) }
    }

    private const val TAG = "PhoneScreenSnapshot"
    private const val REBUILD_INTERVAL_MS = 250L
    private const val MAX_NODES = 800
    private const val MAX_DEPTH = 30
    private const val MAX_TEXT_LENGTH = 120
}
