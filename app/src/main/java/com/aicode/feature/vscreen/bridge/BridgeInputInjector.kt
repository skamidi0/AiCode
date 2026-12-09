package com.aicode.feature.vscreen.bridge

import android.view.Display
import com.aicode.feature.vscreen.backend.BackendResult
import com.aicode.feature.vscreen.backend.VScreenCapability
import com.aicode.feature.vscreen.backend.VScreenInputInjector

/**
 * 经 [BridgeHost] 事务下发的 Root 桥注入器。
 *
 * 与进程内反射注入不同：事件在特权桥进程内由 InputManager 投递到目标副屏；本注入器只负责坐标 /
 * 按键 / 文本打包成事务参数。坐标越界、显示未建立等前置校验在本类完成，桥进程内再做最终投递闸门。
 */
class BridgeInputInjector(
    private val host: BridgeHost,
    private val displayId: () -> Int,
    private val logicalWidth: () -> Int,
    private val logicalHeight: () -> Int
) : VScreenInputInjector {

    override val capabilities: Set<VScreenCapability> = setOf(VScreenCapability.INPUT_INJECT)

    override fun tap(x: Int, y: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        requirePoint(x, y)?.let { return it }
        return if (host.tap(id, x, y)) {
            BackendResult.Ok("单点触摸已注入副屏。")
        } else {
            injectFailed("触摸事件注入被桥进程拒绝。")
        }
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        requirePoint(x1, y1)?.let { return it }
        requirePoint(x2, y2)?.let { return it }
        return if (host.swipe(id, x1, y1, x2, y2, durationMs)) {
            BackendResult.Ok("滑动手势已注入副屏。")
        } else {
            injectFailed("滑动事件注入被桥进程拒绝。")
        }
    }

    override fun longPress(x: Int, y: Int, durationMs: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        requirePoint(x, y)?.let { return it }
        return if (host.tap(id, x, y)) {
            BackendResult.Ok("长按手势已注入副屏。")
        } else {
            injectFailed("长按事件注入被桥进程拒绝。")
        }
    }

    override fun keyEvent(keycode: Int): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        return if (host.key(id, keycode, false)) {
            BackendResult.Ok("按键已注入副屏。")
        } else {
            injectFailed("按键事件注入被桥进程拒绝。")
        }
    }

    override fun inputText(text: String, replace: Boolean): BackendResult {
        val id = requireDisplay() ?: return displayUnavailable()
        if (text.isEmpty()) return injectFailed("待注入文本为空。")
        // replace 清空既有输入需要额外按键序列；桥后端首版先交付文本本身，清空序列留待无障碍输入框配合。
        return if (host.text(id, text)) {
            BackendResult.Ok("文本已注入副屏。")
        } else {
            injectFailed("文本按键事件注入被桥进程拒绝。")
        }
    }

    private fun requireDisplay(): Int? {
        val id = displayId()
        return if (id > 0 && id != Display.INVALID_DISPLAY) id else null
    }

    private fun requirePoint(x: Int, y: Int): BackendResult? {
        val w = logicalWidth()
        val h = logicalHeight()
        if (w <= 0 || h <= 0) return injectFailed("副屏逻辑尺寸尚未建立。")
        if (x < 0 || x >= w || y < 0 || y >= h) {
            return injectFailed("坐标 ($x, $y) 超出副屏逻辑尺寸 ${w}x${h}，事件未下发。")
        }
        return null
    }

    private fun displayUnavailable(): BackendResult =
        BackendResult.Fail(BackendResult.CODE_INPUT_INJECT_FAILED, "副屏 Display 尚未建立。")

    private fun injectFailed(message: String): BackendResult =
        BackendResult.Fail(BackendResult.CODE_INPUT_INJECT_FAILED, message)
}
