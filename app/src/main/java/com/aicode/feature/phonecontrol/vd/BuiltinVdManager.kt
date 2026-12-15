package com.aicode.feature.phonecontrol.vd

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import com.aicode.core.util.FileLogger
import com.aicode.feature.phonecontrol.domain.PhoneAccessibilityService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** PoC 会话状态：只保留建屏、启动和节点核对所需字段。 */
data class BuiltinVdSession(
    val displayId: Int,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val flags: Int,
    val state: String,
    val component: String,
    val frameReady: Boolean,
    val nodeCount: Int
)

/**
 * 内置后台虚拟屏 PoC 管理器。
 *
 * 主进程负责 ImageReader 帧缓存、无障碍节点树和工具结果；Shizuku UserService（shell uid 2000）
 * 负责创建/释放 Display 与把组件启动到目标 Display。当前只验证 vivo Android 14 上能否闭环，
 * 不接入完整 Agent UI、不做手势路由。
 */
@Singleton
class BuiltinVdManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        const val TAG = "BuiltinVdManager"
        const val SERVICE_TAG = "builtin_vd_poc"
        const val BIND_TIMEOUT_MS = 30_000L
        const val FRAME_WAIT_MS = 3_000L
        const val LAUNCH_WAIT_MS = 900L
        const val WIDTH = 540
        const val HEIGHT = 1170
        const val DPI = 240
        const val MAX_NODES = 300
    }

    private val bindMutex = Mutex()

    @Volatile
    private var service: IBuiltinVdService? = null

    @Volatile
    private var pendingBind: CompletableDeferred<IBuiltinVdService>? = null

    @Volatile
    private var session: BuiltinVdSession? = null

    private var frameThread: HandlerThread? = null
    private var imageReader: ImageReader? = null

    @Volatile
    private var latestBitmap: Bitmap? = null
    private val bitmapLock = Any()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val bound = IBuiltinVdService.Stub.asInterface(binder)
            service = bound
            pendingBind?.complete(bound)
            pendingBind = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            pendingBind?.completeExceptionally(IllegalStateException("后台虚拟屏 UserService 已断开"))
            pendingBind = null
        }
    }

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, BuiltinVdPrivilegedService::class.java.name)
        )
            .daemon(false)
            .tag(SERVICE_TAG)
            .processNameSuffix("builtin_vd_poc")
            .debuggable(isDebuggable)
            .version(appVersionCode)
    }

    @Suppress("DEPRECATION")
    private val appVersionCode: Int by lazy {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt() else info.versionCode
        }.getOrDefault(1)
    }

    private val isDebuggable: Boolean by lazy {
        (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    /** 当前会话；未建屏返回 null。 */
    fun currentSession(): BuiltinVdSession? = session

    /** 当前帧的 JPEG Base64；无帧返回 null。 */
    fun screenshotBase64(): String? = synchronized(bitmapLock) {
        latestBitmap ?: return null
        val output = ByteArrayOutputStream()
        latestBitmap!!.compress(Bitmap.CompressFormat.JPEG, 80, output)
        Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    /** 读取目标 Display 的无障碍节点；服务未开启或未建屏返回空列表。 */
    fun nodes(): List<BuiltinVdNode> {
        val displayId = session?.displayId ?: return emptyList()
        return PhoneAccessibilityService.current()?.snapshotDisplayNodes(displayId, MAX_NODES).orEmpty()
    }

    /** 建屏、启动指定应用、等待首帧并读取节点树。 */
    suspend fun prepare(packageName: String): BuiltinVdSession {
        ensureShizukuReady()
        val privileged = ensureBound()
        val reader = ensureImageReader()

        val createResult = withContext(Dispatchers.IO) {
            privileged.createDisplay(WIDTH, HEIGHT, DPI, reader.surface)
        }
        val displayId = createResult.getInt("displayId", -1)
        if (displayId < 0) {
            throw IllegalStateException(
                createResult.getString("error") ?: "特权服务创建虚拟屏失败（displayId=-1）"
            )
        }

        val launcherIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: throw IllegalStateException("找不到 $packageName 的启动入口")
        val component = launcherIntent.component
            ?: throw IllegalStateException("$packageName 启动 Intent 未带 ComponentName")

        val launchResult = withContext(Dispatchers.IO) {
            privileged.launchOnDisplay(displayId, component.flattenToString())
        }
        val launchExit = launchResult.getInt("exitCode", -1)
        if (launchExit != 0) {
            FileLogger.w(
                TAG,
                "应用启动到后台 Display 返回 exit=$launchExit，output=${launchResult.getString("output")}"
            )
        }

        delay(LAUNCH_WAIT_MS)
        val frameReady = waitForFrame(FRAME_WAIT_MS)
        val nodeCount = PhoneAccessibilityService.current()
            ?.snapshotDisplayNodes(displayId, MAX_NODES)
            ?.size ?: 0
        if (PhoneAccessibilityService.current() == null) {
            FileLogger.w(TAG, "无障碍服务未开启，无法读取后台 Display 节点树")
        }

        val result = BuiltinVdSession(
            displayId = displayId,
            width = createResult.getInt("width", WIDTH),
            height = createResult.getInt("height", HEIGHT),
            dpi = createResult.getInt("dpi", DPI),
            flags = createResult.getInt("flags", 0),
            state = createResult.getString("state") ?: "UNKNOWN",
            component = component.flattenToString(),
            frameReady = frameReady,
            nodeCount = nodeCount
        )
        session = result
        return result
    }

    /** 释放 Display、帧缓存并解绑 UserService。 */
    suspend fun release() = bindMutex.withLock {
        runCatching { service?.releaseDisplay() }
        releaseReader()
        session = null
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
            .onFailure { FileLogger.w(TAG, "解绑内置虚拟屏 UserService 失败: ${it.message}") }
        service = null
    }

    private suspend fun ensureShizukuReady() {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!running) throw IllegalStateException("Shizuku 未运行；请先在 Shizuku 内启动服务")
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) throw IllegalStateException("尚未获得 Shizuku 授权")
    }

    private suspend fun ensureBound(): IBuiltinVdService {
        service?.let { return it }
        return bindMutex.withLock {
            service?.let { return@withLock it }
            val deferred = CompletableDeferred<IBuiltinVdService>()
            pendingBind = deferred
            try {
                withContext(Dispatchers.Main) {
                    Shizuku.bindUserService(userServiceArgs, serviceConnection)
                }
                withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
                    ?: throw IllegalStateException("绑定后台虚拟屏 UserService 超时")
            } finally {
                if (pendingBind === deferred) pendingBind = null
            }
        }
    }

    private fun ensureImageReader(): ImageReader {
        imageReader?.let { return it }
        val thread = HandlerThread("builtin-vd-frames").also { it.start() }
        val reader = ImageReader.newInstance(
            WIDTH,
            HEIGHT,
            PixelFormat.RGBA_8888,
            2
        )
        reader.setOnImageAvailableListener({ drainImage(it) }, Handler(thread.looper))
        frameThread = thread
        imageReader = reader
        synchronized(bitmapLock) { latestBitmap = null }
        return reader
    }

    private fun drainImage(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * WIDTH
            val paddedWidth = WIDTH + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, HEIGHT, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            val cropped = if (rowPadding > 0) {
                Bitmap.createBitmap(padded, 0, 0, WIDTH, HEIGHT)
            } else {
                padded
            }
            if (cropped !== padded) padded.recycle()
            synchronized(bitmapLock) {
                latestBitmap?.recycle()
                latestBitmap = cropped
            }
        } catch (e: Throwable) {
            FileLogger.w(TAG, "读取虚拟屏帧失败: ${e.message}", e)
        } finally {
            runCatching { image.close() }
        }
    }

    private suspend fun waitForFrame(timeoutMs: Long): Boolean {
        if (synchronized(bitmapLock) { latestBitmap } != null) return true
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) {
                while (true) {
                    val ready = synchronized(bitmapLock) { latestBitmap } != null
                    if (ready) return@withTimeoutOrNull true
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE") false
            } ?: false
        }
    }

    private fun releaseReader() {
        synchronized(bitmapLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { frameThread?.quitSafely() }
        frameThread = null
    }

}
