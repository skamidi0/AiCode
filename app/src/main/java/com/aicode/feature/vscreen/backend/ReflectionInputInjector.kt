package com.aicode.feature.vscreen.backend

import android.hardware.input.InputManager
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import com.aicode.core.util.FileLogger
import java.lang.reflect.Method

/**
 * 基于反射的定向输入注入器：把触摸 / 按键 / 文本事件钉到当前会话的虚拟显示上，
 * 不经过主屏输入通道。
 *
 * 实现思路（仅借鉴机制，代码独立编写）：
 * - 反射取得 [InputManager]（API 35+ 优先 [InputManagerGlobal]，低版本回退
 *   [InputManager.getInstance]）与其隐藏的 `injectInputEvent(InputEvent, Int)` 方法；
 * - 每个事件下发前反射调用 [InputEvent.setDisplayId]，把事件归属到目标副屏；
 * - 触摸事件由 [MotionEvent.obtain] 构造，按键 / 文本事件走虚拟键盘字符表。
 *
 * 权限前提：本实现依赖系统允许本应用向目标 Display 注入事件。被系统拒绝时
 * `injectInputEvent` 返回 false（或反射调用抛异常），本类一律按失败处理，绝不伪造成功。
 *
 * 构造参数全部为惰性提供者：方法每次调用时再读取最新值，避免持有已释放会话的句柄。
 * 本类不声明 Hilt 注入注解，装配方式由上层后端接线时决定。
 */
class ReflectionInputInjector(
    private val displayId: () -> Int,
    private val logicalWidth: () -> Int,
    private val logicalHeight: () -> Int
) : VScreenInputInjector {

    override val capabilities: Set<VScreenCapability> = setOf(VScreenCapability.INPUT_INJECT)

    /** 反射桥接句柄；反射不可用或方法缺失时 [bridge] 为 null，所有方法返回注入失败。 */
    private val bridge: InjectionBridge? = buildBridge()

    override fun tap(x: Int, y: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        val boundsIssue = requirePoint(x, y)
        if (boundsIssue != null) return boundsIssue

        val downTime = SystemClock.uptimeMillis()
        val down = motionEvent(downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat())
        if (!inject(down, MODE_ASYNC, id)) return injectFailed("触摸按下事件注入被系统拒绝。")

        sleepQuietly(TAP_UP_DELAY_MS)

        val up = motionEvent(downTime, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat())
        return if (inject(up, MODE_WAIT_RESULT, id)) {
            BackendResult.Ok("单点触摸已注入副屏。")
        } else {
            injectFailed("触摸抬起事件注入被系统拒绝。")
        }
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        requirePoint(x1, y1)?.let { return it }
        requirePoint(x2, y2)?.let { return it }

        val totalMs = durationMs.coerceAtLeast(MIN_SWIPE_MS)
        val steps = (totalMs / MOVE_INTERVAL_MS).toInt().coerceIn(MIN_SWIPE_STEPS, MAX_SWIPE_STEPS)
        val startX = x1.toFloat(); val startY = y1.toFloat()
        val endX = x2.toFloat(); val endY = y2.toFloat()
        val downTime = SystemClock.uptimeMillis()
        var lastX = startX; var lastY = startY
        var downSent = false

        try {
            val down = motionEvent(downTime, MotionEvent.ACTION_DOWN, startX, startY)
            if (!inject(down, MODE_ASYNC, id)) return injectFailed("滑动按下事件注入被系统拒绝。")
            downSent = true

            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val px = startX + (endX - startX) * t
                val py = startY + (endY - startY) * t
                sleepQuietly(MOVE_INTERVAL_MS)
                val move = motionEvent(downTime, MotionEvent.ACTION_MOVE, px, py)
                if (!inject(move, MODE_ASYNC, id)) {
                    cancelMotion(downTime, lastX, lastY, id)
                    return injectFailed("滑动移动事件（第 $i/$steps 步）注入被系统拒绝。")
                }
                lastX = px; lastY = py
            }

            sleepQuietly(UP_SETTLE_MS)
            val up = motionEvent(downTime, MotionEvent.ACTION_UP, endX, endY)
            return if (inject(up, MODE_WAIT_RESULT, id)) {
                BackendResult.Ok("滑动手势已注入副屏。")
            } else {
                cancelMotion(downTime, lastX, lastY, id)
                injectFailed("滑动抬起事件注入被系统拒绝。")
            }
        } catch (t: Throwable) {
            if (downSent) cancelMotion(downTime, lastX, lastY, id)
            FileLogger.e(TAG, "swipe 注入异常", t)
            return injectFailed("滑动注入异常：${t.message ?: "未知错误"}")
        }
    }

    override fun longPress(x: Int, y: Int, durationMs: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        requirePoint(x, y)?.let { return it }

        val holdMs = durationMs.coerceAtLeast(0)
        val downTime = SystemClock.uptimeMillis()
        var downSent = false
        try {
            val down = motionEvent(downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat())
            if (!inject(down, MODE_ASYNC, id)) return injectFailed("长按按下事件注入被系统拒绝。")
            downSent = true

            sleepQuietly(holdMs.toLong())

            val up = motionEvent(downTime, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat())
            return if (inject(up, MODE_WAIT_RESULT, id)) {
                BackendResult.Ok("长按手势已注入副屏。")
            } else {
                cancelMotion(downTime, x.toFloat(), y.toFloat(), id)
                injectFailed("长按抬起事件注入被系统拒绝。")
            }
        } catch (t: Throwable) {
            if (downSent) cancelMotion(downTime, x.toFloat(), y.toFloat(), id)
            FileLogger.e(TAG, "longPress 注入异常", t)
            return injectFailed("长按注入异常：${t.message ?: "未知错误"}")
        }
    }

    override fun keyEvent(keycode: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        val downTime = SystemClock.uptimeMillis()

        val down = keyEvent(downTime, KeyEvent.ACTION_DOWN, keycode, metaState = 0)
        if (!inject(down, MODE_ASYNC, id)) return injectFailed("按键按下事件注入被系统拒绝。")

        val up = keyEvent(downTime, KeyEvent.ACTION_UP, keycode, metaState = 0)
        return if (inject(up, MODE_WAIT_RESULT, id)) {
            BackendResult.Ok("按键已注入副屏。")
        } else {
            injectFailed("按键抬起事件注入被系统拒绝。")
        }
    }

    override fun inputText(text: String, replace: Boolean): BackendResult {
        requireDisplay() ?: return displayUnavailable()
        if (text.isEmpty()) return injectFailed("待注入文本为空。")

        val events = runCatching {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
        }.getOrNull()
        if (events.isNullOrEmpty()) {
            return injectFailed("文本字符无法映射为按键事件：${text.take(MAX_PREVIEW_CHARS)}")
        }

        val id = requireDisplay() ?: return displayUnavailable()
        if (replace) clearExistingInput(id)

        var ok = true
        events.forEachIndexed { index, event ->
            val mode = if (index == events.lastIndex) MODE_WAIT_RESULT else MODE_ASYNC
            val reconstructed = KeyEvent(
                event.downTime,
                SystemClock.uptimeMillis(),
                event.action,
                event.keyCode,
                event.repeatCount,
                event.metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                event.scanCode,
                event.flags,
                InputDevice.SOURCE_KEYBOARD
            )
            if (!inject(reconstructed, mode, id)) {
                ok = false
                return@forEachIndexed
            }
        }
        return if (ok) {
            BackendResult.Ok("文本已注入副屏。")
        } else {
            injectFailed("部分文本按键事件注入被系统拒绝。")
        }
    }

    // ── 反射桥接 ──────────────────────────────────────────────────────────────

    private data class InjectionBridge(
        val instance: Any,
        val injectMethod: Method,
        val setDisplayIdMethod: Method
    )

    private fun buildBridge(): InjectionBridge? = runCatching {
        val manager = obtainInputManager() ?: return@runCatching null
        val injectMethod = findInjectMethod(manager) ?: return@runCatching null
        val setDisplayIdMethod = InputEvent::class.java.getMethod(
            "setDisplayId", Int::class.javaPrimitiveType
        )
        InjectionBridge(manager, injectMethod, setDisplayIdMethod)
    }.onFailure {
        FileLogger.e(TAG, "输入注入反射桥接建立失败", it)
    }.getOrNull()

    private fun obtainInputManager(): Any? {
        // InputManagerGlobal 自较新版本提供；低版本设备类不存在，回退隐藏的 InputManager.getInstance()。
        return runCatching {
            val globalCls = Class.forName("android.hardware.input.InputManagerGlobal")
            globalCls.getMethod("getInstance").invoke(null)
        }.getOrNull() ?: runCatching {
            InputManager::class.java.getMethod("getInstance").invoke(null)
        }.getOrNull()
    }

    private fun findInjectMethod(manager: Any): Method? {
        val candidates = sequenceOf(manager.javaClass, InputManager::class.java)
        candidates.forEach { cls ->
            runCatching {
                cls.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun inject(event: InputEvent, mode: Int, displayId: Int): Boolean {
        val bridge = bridge ?: return false
        return runCatching {
            bridge.setDisplayIdMethod.invoke(event, displayId)
            bridge.injectMethod.invoke(bridge.instance, event, mode) as? Boolean ?: false
        }.getOrDefault(false)
    }

    // ── 事件构造与校验 ─────────────────────────────────────────────────────────

    private fun requireDisplay(): Int? {
        val id = displayId()
        return if (id > 0 && id != Display.INVALID_DISPLAY) id else null
    }

    private fun requirePoint(x: Int, y: Int): BackendResult? {
        val w = logicalWidth()
        val h = logicalHeight()
        if (w <= 0 || h <= 0) {
            return injectFailed("副屏逻辑尺寸尚未建立。")
        }
        if (x < 0 || x >= w || y < 0 || y >= h) {
            return injectFailed("坐标 ($x, $y) 超出副屏逻辑尺寸 ${w}x${h}，事件未下发。")
        }
        return null
    }

    private fun motionEvent(
        downTime: Long,
        action: Int,
        x: Float,
        y: Float
    ): MotionEvent {
        val properties = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
            }
        )
        return MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            1,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            -1,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private fun keyEvent(
        downTime: Long,
        action: Int,
        keyCode: Int,
        metaState: Int
    ): KeyEvent = KeyEvent(
        downTime,
        SystemClock.uptimeMillis(),
        action,
        keyCode,
        0,
        metaState,
        KeyCharacterMap.VIRTUAL_KEYBOARD,
        0,
        0,
        InputDevice.SOURCE_KEYBOARD
    )

    /**
     * 最佳努力清空既有输入：HOME 回到行首 → Shift+END 选中到行尾 → DEL 删除。
     *
     * 局限：Android 没有全局全选快捷键；对于多行文本、光标不在行首、或目标控件不响应
     * 标准组合键的场景，本序列不能保证清空全部既有内容。清空失败不阻断后续文本注入。
     */
    private fun clearExistingInput(displayId: Int) {
        val downTime = SystemClock.uptimeMillis()
        sendKey(downTime, KeyEvent.KEYCODE_MOVE_HOME, metaState = 0, displayId = displayId)
        sendKey(downTime, KeyEvent.KEYCODE_SHIFT_LEFT, metaState = 0, displayId = displayId, downOnly = true)
        sendKey(downTime, KeyEvent.KEYCODE_MOVE_END, metaState = KeyEvent.META_SHIFT_ON, displayId = displayId)
        sendKey(downTime, KeyEvent.KEYCODE_SHIFT_LEFT, metaState = 0, displayId = displayId, upOnly = true)
        sendKey(downTime, KeyEvent.KEYCODE_DEL, metaState = 0, displayId = displayId)
    }

    private fun sendKey(
        downTime: Long,
        keyCode: Int,
        metaState: Int,
        displayId: Int,
        downOnly: Boolean = false,
        upOnly: Boolean = false
    ) {
        if (!upOnly) {
            inject(keyEvent(downTime, KeyEvent.ACTION_DOWN, keyCode, metaState), MODE_ASYNC, displayId)
        }
        if (!downOnly) {
            inject(keyEvent(downTime, KeyEvent.ACTION_UP, keyCode, metaState), MODE_ASYNC, displayId)
        }
    }

    /** 中途失败收尾：尽量补发 CANCEL，避免目标控件残留按下态；收尾异常被吞掉。 */
    private fun cancelMotion(downTime: Long, x: Float, y: Float, displayId: Int) {
        runCatching {
            val cancel = motionEvent(downTime, MotionEvent.ACTION_CANCEL, x, y)
            inject(cancel, MODE_ASYNC, displayId)
        }
    }

    private fun sleepQuietly(ms: Long) {
        if (ms <= 0L) return
        runCatching { Thread.sleep(ms) }
    }

    private fun displayUnavailable(): BackendResult =
        BackendResult.Fail(BackendResult.CODE_INPUT_INJECT_FAILED, "副屏 Display 尚未建立。")

    private fun injectFailed(message: String): BackendResult =
        BackendResult.Fail(BackendResult.CODE_INPUT_INJECT_FAILED, message)

    private companion object {
        const val TAG = "ReflectionInputInjector"

        // 与 InputManager 注入模式隐藏常量对齐：0 = ASYNC，1 = WAIT_FOR_RESULT。
        const val MODE_ASYNC = 0
        const val MODE_WAIT_RESULT = 1

        const val TAP_UP_DELAY_MS = 40L
        const val MIN_SWIPE_MS = 50
        const val MOVE_INTERVAL_MS = 16L
        const val MIN_SWIPE_STEPS = 2
        const val MAX_SWIPE_STEPS = 24
        const val UP_SETTLE_MS = 20L
        const val MAX_PREVIEW_CHARS = 32
    }
}
