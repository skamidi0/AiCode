package com.aicode.feature.vscreen.bridge

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.hardware.input.InputManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.Method

/**
 * 特权常驻进程侧的虚拟屏服务（Binder Stub）。
 *
 * 本类运行在 Root/Shell 身份拉起的独立 `app_process` 进程中（见 [BridgeMain]），不依赖 Hilt、
 * 协程或 Application 初始化。它在 Shell 身份包装的系统 Context 上取得 [DisplayManager]，按参考桥的
 * flag 阶梯逐级回退创建带 TRUSTED / OWN_FOCUS 等标志的 [VirtualDisplay]，并常驻持有显示与 Surface，
 * 防止被 GC finalize。
 *
 * 事务协议（与 App 侧 [BridgeHost] 对齐，描述符 [DESCRIPTOR]）：
 *  - CREATE      in: name, w, h, dpi, flags, Surface   out: status(0), displayId, flags, rejected
 *  - RELEASE     in: displayId                        out: status
 *  - PING        out: status, uid, protocol
 *  - INJECT_TAP  in: displayId, x, y                   out: status, injected(0/1)
 *  - INJECT_SWIPE in: displayId, x1,y1,x2,y2,durationMs out: status, injected(0/1)
 *  - INJECT_KEY  in: displayId, keyCode, longPress(0/1) out: status, injected(0/1)
 *  - INJECT_TEXT in: displayId, text                   out: status, injected(0/1)
 *  - DESTROY_CODE: 释放全部显示并退出进程（不在常规事务区间内）。
 *
 * 注意：触摸 / 按键事件只投递给本服务创建的显示；主屏（display 0）永远拒绝。
 */
class BridgeService(private val base: Context?) : Binder() {

    private val lock = Any()
    private val displays = HashMap<Int, VirtualDisplay>()
    private var lastFlags: Int = 0
    private var lastRejected: String = ""

    // ── 输入注入反射句柄 ────────────────────────────────────────────────────────

    private val inputManager: Any? = runCatching {
        runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal")
                .getMethod("getInstance").invoke(null)
        }.getOrNull() ?: InputManager::class.java.getMethod("getInstance").invoke(null)
    }.getOrNull()

    private val injectMethod: Method? = runCatching {
        val manager = inputManager ?: return@runCatching null
        sequenceOf(manager.javaClass, InputManager::class.java)
            .firstNotNullOfOrNull { cls ->
                runCatching {
                    cls.getMethod(
                        "injectInputEvent",
                        InputEvent::class.java,
                        Int::class.javaPrimitiveType
                    )
                }.getOrNull()
            }
    }.getOrNull()

    private val setDisplayIdMethod: Method? = runCatching {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }.getOrNull()

    @SuppressLint("WrongConstant")
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY_CODE) {
            synchronized(lock) {
                displays.values.forEach { runCatching { it.release() } }
                displays.clear()
            }
            System.exit(0)
            return true
        }
        if (code !in CREATE..LAST_CALL) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(DESCRIPTOR)
        val out = reply ?: return true
        try {
            when (code) {
                CREATE -> {
                    val name = data.readString() ?: BRIDGE_DISPLAY_NAME
                    val w = data.readInt()
                    val h = data.readInt()
                    val dpi = data.readInt()
                    val requested = data.readInt()
                    val surface = runCatching {
                        android.view.Surface.CREATOR.createFromParcel(data)
                    }.getOrNull()
                    val vd = create(name, w, h, dpi, requested, surface)
                    val id = vd.display.displayId
                    synchronized(lock) {
                        displays[id] = vd
                    }
                    out.writeInt(0)
                    out.writeInt(id)
                    out.writeInt(lastFlags)
                    out.writeString(lastRejected)
                }
                RELEASE -> {
                    val id = data.readInt()
                    synchronized(lock) {
                        displays.remove(id)?.let { runCatching { it.release() } }
                    }
                    out.writeInt(0)
                }
                PING -> {
                    out.writeInt(0)
                    out.writeInt(Process.myUid())
                    out.writeInt(PROTOCOL)
                }
                INJECT_TAP -> {
                    val id = data.readInt()
                    val x = data.readInt()
                    val y = data.readInt()
                    val ok = injectTap(id, x, y)
                    out.writeInt(0)
                    out.writeInt(if (ok) 1 else 0)
                }
                INJECT_SWIPE -> {
                    val id = data.readInt()
                    val x1 = data.readInt(); val y1 = data.readInt()
                    val x2 = data.readInt(); val y2 = data.readInt()
                    val duration = data.readInt()
                    val ok = injectSwipe(id, x1, y1, x2, y2, duration)
                    out.writeInt(0)
                    out.writeInt(if (ok) 1 else 0)
                }
                INJECT_KEY -> {
                    val id = data.readInt()
                    val key = data.readInt()
                    val longPress = data.readInt() != 0
                    val ok = injectKey(id, key, longPress)
                    out.writeInt(0)
                    out.writeInt(if (ok) 1 else 0)
                }
                INJECT_TEXT -> {
                    val id = data.readInt()
                    val text = data.readString().orEmpty()
                    val ok = injectText(id, text)
                    out.writeInt(0)
                    out.writeInt(if (ok) 1 else 0)
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
        } catch (t: Throwable) {
            System.err.println("vscreen-bridge: tx=$code failed: ${t.javaClass.simpleName}: ${t.message}")
            if (reply != null) {
                reply.setDataPosition(0)
                out.writeInt(1)
                out.writeString(t.message ?: "bridge transaction failed")
            }
            return true
        }
        return true
    }

    // ── Display 创建与 flag 阶梯 ─────────────────────────────────────────────────

    @SuppressLint("WrongConstant")
    private fun create(
        name: String,
        w: Int,
        h: Int,
        dpi: Int,
        requested: Int,
        surface: android.view.Surface?
    ): VirtualDisplay {
        val dm = displayManager()
        val candidates = if (requested != 0) listOf(requested) else defaultFlagLadder()
        var last: Throwable? = null
        val rejected = ArrayList<String>()
        for (f in candidates) {
            try {
                val vd = dm.createVirtualDisplay(name, w, h, dpi, surface, f)
                    ?: throw IllegalStateException("createVirtualDisplay returned null")
                lastFlags = f
                lastRejected = rejected.joinToString("\n")
                return vd
            } catch (t: Throwable) {
                last = t
                rejected += flagNames(f).joinToString("|") + " -> " +
                    "${t.javaClass.simpleName}: ${t.message.orEmpty()}".take(200)
            }
        }
        lastRejected = rejected.joinToString("\n")
        throw last ?: IllegalStateException("no flags tried")
    }

    private fun displayManager(): DisplayManager {
        val ctx = ShellContext(base ?: systemContext())
        val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(ctx)
    }

    private fun systemContext(): Context {
        if (android.os.Looper.getMainLooper() == null) {
            runCatching { android.os.Looper.prepareMainLooper() }
        }
        val at = Class.forName("android.app.ActivityThread")
        val current = runCatching { at.getMethod("currentActivityThread").invoke(null) }
            .getOrNull() ?: at.getMethod("systemMain").invoke(null)
        return at.getMethod("getSystemContext").invoke(current) as Context
    }

    // ── 输入注入 ─────────────────────────────────────────────────────────────────

    private fun mayInject(displayId: Int): Boolean {
        if (displayId == android.view.Display.DEFAULT_DISPLAY) return false
        synchronized(lock) { return displays.containsKey(displayId) }
    }

    private fun inject(event: InputEvent, displayId: Int, mode: Int = 0): Boolean {
        if (!mayInject(displayId)) return false
        val manager = inputManager ?: return false
        val inject = injectMethod ?: return false
        val setDisplayId = setDisplayIdMethod ?: return false
        return runCatching {
            setDisplayId.invoke(event, displayId)
            inject.invoke(manager, event, mode) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun injectTap(id: Int, x: Int, y: Int): Boolean {
        if (!mayInject(id)) return false
        val downTime = SystemClock.uptimeMillis()
        val down = motionEvent(downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat())
        if (!inject(down, id, MODE_ASYNC)) return false
        runCatching { Thread.sleep(TAP_UP_DELAY_MS) }
        val up = motionEvent(downTime, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat())
        return inject(up, id, MODE_WAIT_RESULT)
    }

    private fun injectSwipe(id: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        if (!mayInject(id)) return false
        val total = durationMs.coerceAtLeast(MIN_SWIPE_MS)
        val steps = (total / MOVE_INTERVAL_MS).toInt().coerceIn(MIN_SWIPE_STEPS, MAX_SWIPE_STEPS)
        val downTime = SystemClock.uptimeMillis()
        val startX = x1.toFloat(); val startY = y1.toFloat()
        val endX = x2.toFloat(); val endY = y2.toFloat()
        val down = motionEvent(downTime, MotionEvent.ACTION_DOWN, startX, startY)
        if (!inject(down, id, MODE_ASYNC)) return false
        for (i in 1..steps) {
            val t = i.toFloat() / steps
            val px = startX + (endX - startX) * t
            val py = startY + (endY - startY) * t
            runCatching { Thread.sleep(MOVE_INTERVAL_MS.toLong()) }
            val move = motionEvent(downTime, MotionEvent.ACTION_MOVE, px, py)
            if (!inject(move, id, MODE_ASYNC)) return false
        }
        val up = motionEvent(downTime, MotionEvent.ACTION_UP, endX, endY)
        return inject(up, id, MODE_WAIT_RESULT)
    }

    private fun injectKey(id: Int, code: Int, longPress: Boolean): Boolean {
        if (!mayInject(id)) return false
        val now = SystemClock.uptimeMillis()
        val flags = keyFlags(code)
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
        var ok = inject(down, id)
        if (longPress) {
            runCatching { Thread.sleep(LONG_PRESS_MS) }
            val repeat = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, 1, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags or KeyEvent.FLAG_LONG_PRESS, InputDevice.SOURCE_KEYBOARD)
            ok = inject(repeat, id) && ok
        }
        val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
        return inject(up, id) && ok
    }

    private fun injectText(id: Int, text: String): Boolean {
        if (!mayInject(id)) return false
        if (text.isEmpty()) return true
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
            .getEvents(text.toCharArray()) ?: return false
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
            if (!inject(reconstructed, id, mode)) ok = false
        }
        return ok
    }

    private fun motionEvent(downTime: Long, action: Int, x: Float, y: Float): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
        )
        return MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), action, 1, props, coords,
            0, 0, 1f, 1f, -1, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        )
    }

    private fun keyFlags(code: Int): Int =
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            KeyEvent.FLAG_FROM_SYSTEM or KeyEvent.FLAG_VIRTUAL_HARD_KEY
        } else 0

    // ── flag 阶梯与名称 ───────────────────────────────────────────────────────────

    private fun defaultFlagLadder(): List<Int> {
        val basic = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL
        val out = ArrayList<Int>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            out += basic or TRUSTED or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED or TOUCH_FEEDBACK_DISABLED or
                OWN_FOCUS or DEVICE_DISPLAY_GROUP or STEAL_TOP_FOCUS_DISABLED
            out += basic or TRUSTED or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED or TOUCH_FEEDBACK_DISABLED or
                OWN_FOCUS or DEVICE_DISPLAY_GROUP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            out += basic or TRUSTED or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED or TOUCH_FEEDBACK_DISABLED
            out += basic or TRUSTED or OWN_DISPLAY_GROUP or TOUCH_FEEDBACK_DISABLED
            out += basic or TRUSTED or OWN_DISPLAY_GROUP
            out += basic or TRUSTED
        }
        out += basic
        out += PUBLIC or OWN_CONTENT_ONLY
        return out
    }

    private fun flagNames(flags: Int): List<String> = listOf(
        PUBLIC to "PUBLIC", OWN_CONTENT_ONLY to "OWN_CONTENT_ONLY", SUPPORTS_TOUCH to "SUPPORTS_TOUCH",
        ROTATES_WITH_CONTENT to "ROTATES_WITH_CONTENT", DESTROY_CONTENT_ON_REMOVAL to "DESTROY_CONTENT_ON_REMOVAL",
        TRUSTED to "TRUSTED", OWN_DISPLAY_GROUP to "OWN_DISPLAY_GROUP", ALWAYS_UNLOCKED to "ALWAYS_UNLOCKED",
        TOUCH_FEEDBACK_DISABLED to "TOUCH_FEEDBACK_DISABLED", OWN_FOCUS to "OWN_FOCUS",
        DEVICE_DISPLAY_GROUP to "DEVICE_DISPLAY_GROUP", STEAL_TOP_FOCUS_DISABLED to "STEAL_TOP_FOCUS_DISABLED"
    ).filter { flags and it.first != 0 }.map { it.second }

    /** 以 com.android.shell 身份呈现，使 DisplayManagerService 的包名 / uid 校验通过。 */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL_PKG
        override fun getOpPackageName(): String = SHELL_PKG
        override fun getApplicationContext(): Context = this
        override fun getAttributionSource(): AttributionSource =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val uid = Process.myUid()
                val builder = AttributionSource.Builder(uid)
                if (uid != 0) builder.setPackageName(SHELL_PKG)
                builder.build()
            } else super.getAttributionSource()
    }

    companion object {
        const val DESCRIPTOR = "com.aicode.feature.vscreen.bridge.BridgeService"
        const val BRIDGE_DISPLAY_NAME = "aicode-vscreen"

        const val CREATE = IBinder.FIRST_CALL_TRANSACTION
        const val RELEASE = IBinder.FIRST_CALL_TRANSACTION + 1
        const val PING = IBinder.FIRST_CALL_TRANSACTION + 2
        const val INJECT_TAP = IBinder.FIRST_CALL_TRANSACTION + 3
        const val INJECT_SWIPE = IBinder.FIRST_CALL_TRANSACTION + 4
        const val INJECT_KEY = IBinder.FIRST_CALL_TRANSACTION + 5
        const val INJECT_TEXT = IBinder.FIRST_CALL_TRANSACTION + 6
        const val LAST_CALL = INJECT_TEXT

        const val PROTOCOL = 1
        const val DESTROY_CODE = 16777115
        private const val SHELL_PKG = "com.android.shell"

        // DisplayManager.VIRTUAL_DISPLAY_FLAG_*（部分为 @hide）。
        private const val PUBLIC = 1 shl 0
        private const val OWN_CONTENT_ONLY = 1 shl 3
        private const val SUPPORTS_TOUCH = 1 shl 6
        private const val ROTATES_WITH_CONTENT = 1 shl 7
        private const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val TRUSTED = 1 shl 10
        private const val OWN_DISPLAY_GROUP = 1 shl 11
        private const val ALWAYS_UNLOCKED = 1 shl 12
        private const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
        private const val OWN_FOCUS = 1 shl 14
        private const val DEVICE_DISPLAY_GROUP = 1 shl 15
        private const val STEAL_TOP_FOCUS_DISABLED = 1 shl 16

        private const val MODE_ASYNC = 0
        private const val MODE_WAIT_RESULT = 1
        private const val TAP_UP_DELAY_MS = 40L
        private const val LONG_PRESS_MS = 600L
        private const val MIN_SWIPE_MS = 50
        private const val MOVE_INTERVAL_MS = 16
        private const val MIN_SWIPE_STEPS = 2
        private const val MAX_SWIPE_STEPS = 24
    }
}
