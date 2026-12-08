package com.aicode.feature.vscreen.tool

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.Base64
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.vscreen.backend.BackendResult
import com.aicode.feature.vscreen.backend.InProcessVScreenBackend
import com.aicode.feature.vscreen.backend.RootVScreenBackend
import com.aicode.feature.vscreen.backend.ShizukuVScreenBackend
import com.aicode.feature.vscreen.backend.VScreenBackend
import com.aicode.feature.vscreen.backend.VScreenCapability
import com.aicode.feature.vscreen.backend.VScreenInputInjector
import com.aicode.feature.vscreen.backend.VScreenNodeReader
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import com.aicode.feature.vscreen.domain.VScreenProtectedPackages
import com.aicode.feature.vscreen.domain.VScreenSessionManager
import com.aicode.feature.vscreen.domain.VScreenSessionState
import com.aicode.feature.vscreen.domain.toFriendlyMessage
import com.aicode.feature.vscreen.overlay.VScreenFloatingService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [VScreenControlGateway] 的装配实现：桥接 [VScreenSessionManager] 状态机与进程内后端骨架。
 *
 * 本类只做会话/后端状态桥接与结构化结果映射；参数校验、租约与坐标边界判断留在
 * [VScreenControlTool]。特权能力（节点读取、定向注入、应用真实启动）在后端未提供时返回
 * [GatewayResult.Error] 与稳定错误码，不伪造成功。
 */
@Singleton
class VScreenControlGatewayImpl @Inject constructor(
    private val manager: VScreenSessionManager,
    private val inProcessBackend: InProcessVScreenBackend,
    private val shizukuBackend: ShizukuVScreenBackend,
    private val rootBackend: RootVScreenBackend,
    private val settings: VScreenSettingsRepository,
    @ApplicationContext private val context: Context
) : VScreenControlGateway {

    private val backend: VScreenBackend
        get() = when (settings.snapshot.backend) {
            com.aicode.feature.vscreen.domain.VScreenBackendPreference.SHIZUKU -> shizukuBackend
            com.aicode.feature.vscreen.domain.VScreenBackendPreference.ROOT -> rootBackend
            com.aicode.feature.vscreen.domain.VScreenBackendPreference.AUTO -> shizukuBackend
        }

    init {
        manager.attachBackend(backend)
    }

    override val ready: Boolean
        get() = settings.snapshot.enabled &&
            manager.currentRecord().state != VScreenSessionState.INACTIVE

    override suspend fun snapshot(): VScreenSessionSnapshot {
        manager.attachBackend(backend)
        val record = manager.currentRecord()
        val capabilities = backend.probe()
        val sessionActive = record.state == VScreenSessionState.RUNNING ||
            record.state == VScreenSessionState.TAKEOVER
        return VScreenSessionSnapshot(
            enabled = settings.snapshot.enabled,
            backendReady = capabilities.available && sessionActive,
            sessionState = record.state,
            lease = record.lease,
            generation = record.generation,
            logicalWidth = record.logicalWidth,
            logicalHeight = record.logicalHeight,
            frameAvailable = record.frameAvailable,
            staleGeneration = record.observationStale,
            topPackage = record.topPackage,
            backendAvailable = capabilities.available,
            backendDiagnostics = capabilities.diagnostics
        )
    }

    override suspend fun createSession(width: Int, height: Int, density: Int, rotation: Int): GatewayResult {
        attachOverlayController()
        VScreenFloatingService.show(context)
        val error = manager.startSession(width, height, density, rotation)
            ?: return GatewayResult.Success(
                buildJsonObject {
                    put("width", width)
                    put("height", height)
                    put("rotation", rotation)
                }
            )
        VScreenFloatingService.hide(context)
        return GatewayResult.Error(error.toFriendlyMessage(), domainGatewayCode(error.name))
    }

    override suspend fun releaseSession(): GatewayResult {
        manager.stop()
        VScreenFloatingService.hide(context)
        return GatewayResult.Success(JsonPrimitive("虚拟屏会话已释放"))
    }

    override suspend fun stopSession(): GatewayResult {
        manager.stop()
        VScreenFloatingService.hide(context)
        return GatewayResult.Success(JsonPrimitive("虚拟屏当前动作已停止"))
    }

    override suspend fun listApps(thirdPartyOnly: Boolean): GatewayResult {
        val pm = context.packageManager
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrElse {
            return GatewayResult.Error("读取已安装应用列表失败：${it.message}", "CAPABILITY_UNAVAILABLE")
        }

        val entries = apps.mapNotNull { app ->
            val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (thirdPartyOnly && isSystem) return@mapNotNull null
            val label = runCatching { app.loadLabel(pm).toString() }
                .getOrDefault(app.packageName)
            GatewayResult.AppEntry(
                packageName = app.packageName,
                label = label,
                thirdParty = !isSystem,
                denied = settings.isPackageDenied(app.packageName),
                protected = VScreenProtectedPackages.isProtected(app.packageName)
            )
        }
        return GatewayResult.AppList(entries)
    }

    override suspend fun openApp(packageName: String, uri: String?): GatewayResult {
        manager.touchActivity()
        val sessionId = manager.currentRecord().sessionId
        val result = backend.launchApp(sessionId, packageName, uri)
        if (!result.ok) {
            return GatewayResult.Error(result.message, gatewayCode(result.code))
        }
        manager.updateForeground(result.taskInfo?.topPackage, result.taskInfo?.topActivity)
        return GatewayResult.Launch(
            packageName = packageName,
            launchedOnSecondary = result.onSecondaryDisplay,
            topActivity = result.taskInfo?.topActivity
        )
    }

    override suspend fun readNodes(): GatewayResult {
        val record = manager.currentRecord()
        if (VScreenCapability.NODE_READ !in record.capabilities) {
            return GatewayResult.Error("当前后端不提供副屏节点读取能力。", "CAPABILITY_UNAVAILABLE")
        }
        if (!VScreenNodeReader.isReady()) {
            return GatewayResult.Error(
                "副屏无障碍服务尚未连接，节点读取不可用。",
                BackendResult.CODE_A11Y_NOT_READY
            )
        }
        val nodes = VScreenNodeReader.readNodes(record.displayId)
        return GatewayResult.NodeList(
            nodes.map { snapshot ->
                GatewayResult.NodeEntry(
                    nodeId = snapshot.nodeId,
                    role = snapshot.role,
                    label = snapshot.label,
                    bounds = snapshot.bounds
                )
            }
        )
    }

    override suspend fun tap(x: Int, y: Int): GatewayResult =
        withInjector { injector -> injector.tap(x, y) }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): GatewayResult =
        withInjector { injector -> injector.swipe(x1, y1, x2, y2, durationMs) }

    override suspend fun longPress(x: Int, y: Int, durationMs: Int): GatewayResult =
        withInjector { injector -> injector.longPress(x, y, durationMs) }

    override suspend fun inputText(text: String, replace: Boolean): GatewayResult {
        val record = manager.currentRecord()
        // 优先走无障碍 SET_TEXT：直接写入焦点输入框、保留中文等字符；服务未连接或无匹配节点时回退按键事件注入。
        if (VScreenCapability.NODE_READ in record.capabilities && VScreenNodeReader.isReady()) {
            if (VScreenNodeReader.setTextOnEditable(record.displayId, text, replace)) {
                return GatewayResult.Success(JsonPrimitive("文本已写入副屏输入框。"))
            }
        }
        return withInjector { injector -> injector.inputText(text, replace) }
    }

    override suspend fun keyEvent(keycode: String): GatewayResult {
        val androidKey = resolveKeycode(keycode)
            ?: return GatewayResult.Error("不支持的按键：$keycode", "PARAMETER_INVALID")
        return withInjector { injector -> injector.keyEvent(androidKey) }
    }

    override suspend fun latestFrame(): VScreenFrameInfo? {
        val record = manager.currentRecord()
        val snapshot = backend.captureFrame(record.sessionId) ?: return null
        manager.applyFrame(snapshot)
        val image = snapshot.bitmap?.let { encodeJpeg(it) }
        return VScreenFrameInfo(
            width = snapshot.logicalWidth,
            height = snapshot.logicalHeight,
            rotation = snapshot.rotation,
            frameVersion = snapshot.frameVersion,
            capturedAtMs = snapshot.capturedAtMs,
            image = image
        )
    }

    override suspend fun takeover(): GatewayResult {
        manager.takeover()
        return GatewayResult.Success(JsonPrimitive("已请求用户接管副屏操作"))
    }

    override suspend fun handoffMain(reason: String): GatewayResult {
        manager.releaseTakeover()
        return GatewayResult.Success(JsonPrimitive("已将控制权交还 Agent：$reason"))
    }

    // ── 内部辅助 ──────────────────────────────────────────────────────────────

    private fun attachOverlayController() {
        runCatching {
            // 悬浮窗服务通过静态引用读取控制器；网关创建会话前先挂载，避免服务启动时控制器为空。
            VScreenFloatingService.attachController(manager)
        }
    }

    private fun withInjector(block: (VScreenInputInjector) -> BackendResult): GatewayResult {
        manager.touchActivity()
        val record = manager.currentRecord()
        if (VScreenCapability.INPUT_INJECT !in record.capabilities) {
            return GatewayResult.Error("当前后端不提供定向输入注入能力。", "CAPABILITY_UNAVAILABLE")
        }
        val injector = backend.inputInjector(record.sessionId)
            ?: return GatewayResult.Error("当前后端不提供定向输入注入能力。", "CAPABILITY_UNAVAILABLE")
        return backendResult(block(injector))
    }

    private fun backendResult(result: BackendResult): GatewayResult =
        if (result.success) {
            GatewayResult.Success(JsonPrimitive("操作已下发到副屏"))
        } else {
            GatewayResult.Error(result.message, gatewayCode(result.code))
        }

    private fun gatewayCode(backendCode: String?): String = when (backendCode) {
        BackendResult.CODE_CAPABILITY_UNAVAILABLE -> "CAPABILITY_UNAVAILABLE"
        BackendResult.CODE_SESSION_INACTIVE -> "SESSION_NOT_READY"
        BackendResult.CODE_GENERATION_EXPIRED -> "GENERATION_STALE"
        BackendResult.CODE_LAUNCHED_ON_MAIN_DISPLAY -> "LAUNCHED_ON_MAIN_DISPLAY"
        BackendResult.CODE_DISPLAY_REJECTED -> "DISPLAY_REJECTED"
        BackendResult.CODE_TRUSTED_DISPLAY_DENIED -> "TRUSTED_DISPLAY_DENIED"
        BackendResult.CODE_UNAVAILABLE -> "SESSION_NOT_READY"
        BackendResult.CODE_INPUT_INJECT_FAILED -> "INPUT_INJECT_FAILED"
        BackendResult.CODE_A11Y_NOT_READY -> "A11Y_NOT_READY"
        else -> "VSCREEN_INTERNAL_ERROR"
    }

    private fun domainGatewayCode(domainCode: String): String = when (domainCode) {
        "CAPABILITY_UNAVAILABLE" -> "CAPABILITY_UNAVAILABLE"
        "SESSION_INACTIVE" -> "SESSION_NOT_READY"
        "GENERATION_EXPIRED" -> "GENERATION_STALE"
        "LEASE_HELD_BY_USER" -> "LEASE_HELD_BY_USER"
        "LAUNCHED_ON_MAIN_DISPLAY" -> "LAUNCHED_ON_MAIN_DISPLAY"
        "DISPLAY_REJECTED" -> "DISPLAY_REJECTED"
        "TRUSTED_DISPLAY_DENIED" -> "TRUSTED_DISPLAY_DENIED"
        "BACKEND_UNAVAILABLE" -> "SESSION_NOT_READY"
        else -> "VSCREEN_INTERNAL_ERROR"
    }

    private fun resolveKeycode(keycode: String): Int? = when (keycode) {
        "BACK" -> android.view.KeyEvent.KEYCODE_BACK
        "HOME" -> android.view.KeyEvent.KEYCODE_HOME
        "RECENT" -> android.view.KeyEvent.KEYCODE_APP_SWITCH
        "ENTER" -> android.view.KeyEvent.KEYCODE_ENTER
        "MENU" -> android.view.KeyEvent.KEYCODE_MENU
        "NOTIFICATIONS" -> android.view.KeyEvent.KEYCODE_NOTIFICATION
        "QUICK_SETTINGS" -> android.view.KeyEvent.KEYCODE_SETTINGS
        else -> keycode.toIntOrNull()
    }

    private fun encodeJpeg(bitmap: Bitmap): AgentImage? = runCatching {
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        AgentImage(
            mimeType = "image/jpeg",
            base64Data = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        )
    }.getOrNull()

    private companion object {
        const val JPEG_QUALITY = 80
    }
}
