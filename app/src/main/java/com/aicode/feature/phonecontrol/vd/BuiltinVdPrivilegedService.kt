package com.aicode.feature.phonecontrol.vd

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.aicode.core.util.FileLogger
import java.util.concurrent.TimeUnit

/**
 * Shizuku/Root 进程内运行的后台虚拟屏后端。
 *
 * PoC 阶段只验证闭环：建屏、列出 Display、把指定组件启动到目标 Display。截图节点树由主进程
 * 通过 ImageReader Surface 和无障碍服务读取，避免在特权进程里持有 App Context。
 */
class BuiltinVdPrivilegedService : IBuiltinVdService.Stub() {

    private companion object {
        const val TAG = "BuiltinVdPrivService"

        const val FLAG_PUBLIC = 1
        const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 4
        const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        const val FLAG_TRUSTED = 1 shl 10
        const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        const val FLAG_OWN_FOCUS = 1 shl 14

        const val KEY_DISPLAY_ID = "displayId"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_DPI = "dpi"
        const val KEY_FLAGS = "flags"
        const val KEY_STATE = "state"
        const val KEY_ERROR = "error"
        const val KEY_OUTPUT = "output"
        const val KEY_EXIT_CODE = "exitCode"
        const val KEY_IDS = "ids"
        const val KEY_NAMES = "names"
        const val KEY_STATES = "states"
    }

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    override fun destroy() {
        runCatching { releaseLocked() }
        System.exit(0)
    }

    override fun ping(): Bundle = Bundle().apply {
        putInt(KEY_DISPLAY_ID, virtualDisplay?.display?.displayId ?: -1)
    }

    override fun createDisplay(width: Int, height: Int, dpi: Int, surface: Surface?): Bundle {
        val result = Bundle()
        return try {
            val flags = FLAG_PUBLIC or FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or
                FLAG_ALWAYS_UNLOCKED or FLAG_OWN_FOCUS
            val displayManager = displayManager()
            val display = displayManager.createVirtualDisplay(
                "AiCode-Builtin-VD",
                width,
                height,
                dpi,
                surface,
                flags,
                null,
                null as Handler?
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")

            virtualDisplay = display
            result.putInt(KEY_DISPLAY_ID, display.display.displayId)
            result.putInt(KEY_WIDTH, width)
            result.putInt(KEY_HEIGHT, height)
            result.putInt(KEY_DPI, dpi)
            result.putInt(KEY_FLAGS, flags)
            result.putString(KEY_STATE, display.display.stateName())
            result
        } catch (e: Throwable) {
            FileLogger.w(TAG, "创建内置虚拟屏失败: ${e.message}", e)
            result.putInt(KEY_DISPLAY_ID, -1)
            result.putString(KEY_ERROR, "${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            result
        }
    }

    override fun releaseDisplay(): Bundle {
        releaseLocked()
        return Bundle().apply { putInt(KEY_DISPLAY_ID, -1) }
    }

    override fun launchOnDisplay(displayId: Int, componentName: String): Bundle {
        val result = Bundle()
        var process: Process? = null
        return try {
            process = ProcessBuilder(
                "am", "start",
                "--display", displayId.toString(),
                "-n", componentName
            ).redirectErrorStream(true).start()
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { output.appendLine(it) }
                    }
                }
            }
            reader.start()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            reader.join(1_000L)
            result.putString(KEY_OUTPUT, output.toString().trim())
            result.putInt(KEY_EXIT_CODE, if (finished) process.exitValue() else -1)
            result
        } catch (e: Throwable) {
            result.putString(KEY_OUTPUT, e.message ?: "启动到后台 Display 失败")
            result.putInt(KEY_EXIT_CODE, -2)
            result
        } finally {
            process?.destroy()
        }
    }

    override fun listDisplays(): Bundle {
        val result = Bundle()
        return try {
            val displays = displayManager().displays
            result.putIntArray(KEY_IDS, IntArray(displays.size) { displays[it].displayId })
            result.putStringArray(KEY_NAMES, Array(displays.size) { displays[it].name ?: "" })
            result.putStringArray(KEY_STATES, Array(displays.size) { displays[it].stateName() })
            result
        } catch (e: Throwable) {
            result.putString(KEY_ERROR, "${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            result
        }
    }

    private fun releaseLocked() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
    }

    private fun displayManager(): DisplayManager {
        val context = systemContext()
        val constructor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
        constructor.isAccessible = true
        return constructor.newInstance(context) as DisplayManager
    }

    @SuppressLint("PrivateApi")
    private fun systemContext(): Context {
        if (Looper.myLooper() == null) Looper.prepareMainLooper()
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val current = runCatching {
            activityThreadClass.getMethod("currentActivityThread").invoke(null)
        }.getOrNull() ?: activityThreadClass.getMethod("systemMain").invoke(null)
        return activityThreadClass.getMethod("getSystemContext").invoke(current) as Context
    }

    private fun android.view.Display.stateName(): String = when (state) {
        android.view.Display.STATE_ON -> "ON"
        android.view.Display.STATE_OFF -> "OFF"
        android.view.Display.STATE_DOZE -> "DOZE"
        android.view.Display.STATE_SUSPENDED -> "SUSPENDED"
        else -> "STATE_$state"
    }
}
