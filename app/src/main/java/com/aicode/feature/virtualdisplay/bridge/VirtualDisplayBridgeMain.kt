package com.aicode.feature.virtualdisplay.bridge

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.Display
import android.view.Surface
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayRoutingPolicy
import org.lsposed.hiddenapibypass.HiddenApiBypass
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayTaskMover
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * 特权子进程入口（由 `app_process` 启动，不经过 Zygote bindApplication）。
 *
 * 两条命令：
 *  1. `hold_display`：经 [VirtualDisplaySurfaceProvider] 取回主进程寄存的 Surface，以特权身份创建
 *     带 TRUSTED / OWN_FOCUS / STEAL_TOP_FOCUS_DISABLED 标志的 VirtualDisplay，输出
 *     [READY_PREFIX]:<displayId> 后保持存活；stdin 断开即释放。
 *  2. `move_to_main`：通过 ActivityTaskManager 反射把目标 RootTask 迁回物理主屏，输出一次结果后退出。
 *
 * 仅允许 Root uid 0、System uid 1000 与 Shizuku shell uid 2000 进入；shell 身份能否拿到受信任
 * Display 由系统 DMS 校验，失败时通过 [RESULT_PREFIX] 返回真实原因，不回退普通应用通道。
 */
internal object VirtualDisplayBridgeMain {
    const val READY_PREFIX = "AICODE_VD_READY:"
    const val RESULT_PREFIX = "AICODE_VD_RESULT:"

    private const val TASK_MAIN_PACKAGE = "AicodeVirtualDisplay"

    @Volatile
    private var retainedDisplay: VirtualDisplay? = null

    @Volatile
    private var retainedSurface: Surface? = null

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val uid = Process.myUid()
            if (uid != Process.ROOT_UID && uid != Process.SYSTEM_UID && uid != Process.SHELL_UID) {
                println(
                    RESULT_PREFIX + JSONObject()
                        .put("ok", false)
                        .put("code", "PRIVILEGE_UID_REQUIRED")
                        .put("uid", uid)
                )
                exitProcess(1)
            }
            exemptHiddenApis()
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            println("AICODE_VD_STAGE:bridge_ready")
            System.out.flush()

            val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            val firstLine = reader.readLine()?.trim().orEmpty()
            if (firstLine.isEmpty()) {
                println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "STDIN_EOF"))
                System.out.flush()
                exitProcess(1)
            }
            val request = JSONObject(firstLine)

            when (request.optString("action")) {
                "hold_display" -> holdDisplay(request, reader)
                "move_to_main" -> {
                    println(RESULT_PREFIX + moveToMain(request).toString())
                    exitProcess(0)
                }
                else -> {
                    println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "UNKNOWN_ACTION"))
                    exitProcess(1)
                }
            }
        } catch (t: Throwable) {
            println(
                RESULT_PREFIX + JSONObject()
                    .put("ok", false)
                    .put("code", "BRIDGE_ERROR")
                    .put("type", t.javaClass.simpleName)
            )
            exitProcess(1)
        }
    }

    private fun holdDisplay(request: JSONObject, reader: BufferedReader) {
        val userId = request.optInt("user_id", 0)
        val token = request.optString("surface_token")
        val authority = request.optString("authority")
        val width = request.optInt("width", 1080).coerceIn(MIN_SIDE, MAX_SIDE)
        val height = request.optInt("height", 2400).coerceIn(MIN_SIDE, MAX_SIDE)
        val densityDpi = request.optInt("density_dpi", 420).coerceIn(120, 960)

        println("AICODE_VD_STAGE:acquire_surface")
        System.out.flush()
        val surface = acquireSurface(userId, token, authority)
        if (surface == null || !surface.isValid) {
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "SURFACE_UNAVAILABLE"))
            System.out.flush()
            exitProcess(1)
        }
        println("AICODE_VD_STAGE:surface_ready")
        System.out.flush()

        // Root uid 0 先切到 system uid 1000，以通过 DMS 对受信任 Display 的权限校验；失败不回退普通通道。
        switchToSystemUidIfPossible()

        println("AICODE_VD_STAGE:create_display")
        System.out.flush()
        val display = createTrustedVirtualDisplay(surface, width, height, densityDpi)
        if (display == null) {
            runCatching { surface.release() }
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "CREATE_DISPLAY_FAILED"))
            exitProcess(1)
        }

        val displayId = display.display?.displayId ?: Display.INVALID_DISPLAY
        if (displayId <= 0) {
            runCatching { display.release() }
            runCatching { surface.release() }
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "INVALID_DISPLAY_ID"))
            exitProcess(1)
        }

        val flags = display.display.flags
        if (!VirtualDisplayRoutingPolicy.hasRequiredDisplayFlags(flags)) {
            releaseRetained()
            println(
                RESULT_PREFIX + JSONObject()
                    .put("ok", false)
                    .put("code", "DISPLAY_ISOLATION_UNAVAILABLE")
                    .put("reason", "MISSING_DISPLAY_FLAGS")
                    .put("flags", "0x${Integer.toHexString(flags)}")
                    .put("missing", VirtualDisplayRoutingPolicy.missingDisplayFlagsDescription(flags))
                    .put("uid", Process.myUid())
            )
            exitProcess(1)
        }

        retainedDisplay = display
        retainedSurface = surface
        println("$READY_PREFIX$displayId")
        System.out.flush()

        val watcher = Thread({
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.trim() == "release") break
                }
            } catch (_: Throwable) {
                // 管道关闭或宿主取消任务，走 finally 释放。
            } finally {
                Looper.getMainLooper()?.let { mainHandler ->
                    android.os.Handler(mainHandler).post {
                        releaseRetained()
                        exitProcess(0)
                    }
                } ?: releaseRetained()
            }
        }, "aicode-vd-stdin-watcher")
        watcher.isDaemon = true
        watcher.start()

        try {
            Looper.loop()
        } finally {
            releaseRetained()
        }
        exitProcess(0)
    }

    private fun releaseRetained() {
        val vd = retainedDisplay
        val surf = retainedSurface
        retainedDisplay = null
        retainedSurface = null
        runCatching { vd?.release() }
        runCatching { surf?.release() }
    }

    @Suppress("DEPRECATION")
    private fun createTrustedVirtualDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int
    ): VirtualDisplay? = runCatching<VirtualDisplay?> {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = activityThreadClass.getMethod("systemMain").invoke(null)
        val systemContext = activityThreadClass.getMethod("getSystemContext").invoke(thread) as Context

        val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val dmg = dmgClass.getMethod("getInstance").invoke(null)
        val legacyCreate = dmgClass.methods.firstOrNull { method ->
            method.name == "createVirtualDisplay" &&
                method.parameterCount >= 6 &&
                method.parameterTypes[0] == Context::class.java &&
                method.parameterTypes[4] == Surface::class.java
        }
        if (legacyCreate != null) {
            legacyCreate.invoke(
                dmg,
                systemContext,
                VirtualDisplayRoutingPolicy.VIRTUAL_DISPLAY_NAME,
                width,
                height,
                densityDpi,
                surface,
                VirtualDisplayRoutingPolicy.TRUSTED_INTERACTIVE_FLAGS
            ) as? VirtualDisplay
        } else {
            val dm = systemContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.createVirtualDisplay(
                VirtualDisplayRoutingPolicy.VIRTUAL_DISPLAY_NAME,
                width,
                height,
                densityDpi,
                surface,
                VirtualDisplayRoutingPolicy.TRUSTED_INTERACTIVE_FLAGS
            )
        }
    }.getOrNull()

    private fun acquireSurface(userId: Int, token: String, authority: String): Surface? {
        if (token.isBlank() || authority.isBlank()) return null
        val activityManager = runCatching {
            Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        }.getOrNull() ?: return null
        val binderToken = Binder()
        val providerHolder = runCatching {
            Class.forName("android.app.IActivityManager")
                .getMethod(
                    "getContentProviderExternal",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    IBinder::class.java,
                    String::class.java
                )
                .invoke(activityManager, authority, userId, binderToken, TASK_MAIN_PACKAGE)
        }.getOrNull() ?: return null

        try {
            val provider = providerHolder.javaClass.getField("provider").get(providerHolder) ?: return null
            val iContentProvider = Class.forName("android.content.IContentProvider")
            val callMethod = iContentProvider.methods.firstOrNull {
                it.name == "call" && it.parameterCount == 5
            } ?: return null
            val attribution = runCatching {
                android.content.AttributionSource.Builder(Process.myUid())
                    .setPackageName("root")
                    .build()
            }.getOrNull()

            val args = arrayOfNulls<Any?>(5)
            args[0] = if (callMethod.parameterTypes[0] == android.content.AttributionSource::class.java) {
                attribution
            } else {
                null
            }
            args[1] = authority
            args[2] = VirtualDisplaySurfaceProvider.METHOD_PROVIDE_SURFACE
            args[3] = null
            args[4] = android.os.Bundle().apply {
                putString(VirtualDisplaySurfaceProvider.EXTRA_TOKEN, token)
            }
            val reply = callMethod.invoke(provider, *args) as? android.os.Bundle ?: return null
            reply.classLoader = Surface::class.java.classLoader
            @Suppress("UNCHECKED_CAST")
            val replySurface = reply.getParcelable(VirtualDisplaySurfaceProvider.EXTRA_SURFACE) as Surface?
            return replySurface
        } finally {
            runCatching {
                Class.forName("android.app.IActivityManager")
                    .getMethod(
                        "removeContentProviderExternalAsUser",
                        String::class.java,
                        IBinder::class.java,
                        Int::class.javaPrimitiveType
                    )
                    .invoke(activityManager, authority, binderToken, userId)
            }
        }
        return null
    }

    private fun exemptHiddenApis() {
        runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/os/",
                "Landroid/view/",
                "Landroid/hardware/display/",
                "Landroid/app/"
            )
        }
    }

    private fun switchToSystemUidIfPossible() {
        runCatching {
            if (Process.myUid() == Process.ROOT_UID) {
                android.system.Os.setuid(Process.SYSTEM_UID)
            }
        }
    }

    private fun moveToMain(request: JSONObject): JSONObject {
        val displayId = request.optInt("display_id", Display.INVALID_DISPLAY)
        val packageName = request.optString("package_name").trim()
        val atmService = resolveActivityTaskManager()
        val result = VirtualDisplayTaskMover.moveVirtualTaskToMainDisplay(
            atmService = atmService,
            virtualDisplayId = displayId,
            expectedPackage = packageName,
            focusAfterMove = true
        )
        return JSONObject()
            .put("ok", result.ok)
            .put("code", result.code)
            .put("taskId", result.taskId)
            .put("source", result.source)
            .put("errorType", result.errorType)
    }

    private fun resolveActivityTaskManager(): Any? {
        val smClass = Class.forName("android.os.ServiceManager")
        val binder = smClass.getMethod("getService", String::class.java)
            .invoke(null, "activity") as? IBinder ?: return null
        return runCatching<Any?> {
            val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
            stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull() ?: runCatching<Any?> {
            val legacyStub = Class.forName("android.app.IActivityManager\$Stub")
            legacyStub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
    }

    private const val MIN_SIDE = 320
    private const val MAX_SIDE = 4096
}
