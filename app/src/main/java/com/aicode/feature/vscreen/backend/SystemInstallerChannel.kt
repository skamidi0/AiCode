package com.aicode.feature.vscreen.backend

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.aicode.core.util.ApkInstaller
import com.aicode.feature.vscreen.domain.VScreenPackageAction
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * 系统安装/卸载器通道：通过系统 Intent 把安装器 / 卸载器界面路由到副屏。
 *
 * - 安装：`ACTION_VIEW` + APK MIME Type，FileProvider 授权读取缓存 APK；
 * - 卸载：`ACTION_DELETE` + `package:` URI；
 * - 落点：`ActivityOptions.makeBasic().setLaunchDisplayId(vscreenDisplayId)`；
 *   minSdk 26，该方法自 API 26 起可用；版本分支兜底为不带 displayId 启动并在结果中标注限制。
 *
 * 本通道不做静默安装 / 卸载：系统弹窗确认仍需用户在副屏完成；通道只保证界面被送到副屏，
 * 真正结果由任务记录器结合后续 PackageManager 查询 / 会话状态轮询（后续阶段接线）。
 */
class SystemInstallerChannel @Inject constructor(
    @param:ApplicationContext private val context: Context
) : VScreenPackageChannel {

    override val backend: VScreenPackageBackend = VScreenPackageBackend.SYSTEM_INSTALLER

    override suspend fun isAvailable(request: VScreenChannelRequest): Boolean = true

    override suspend fun execute(request: VScreenChannelRequest): VScreenChannelResult {
        if (request.vscreenDisplayId < 0) {
            return VScreenChannelResult.Failed(
                backend = backend,
                errorCode = "DISPLAY_MISMATCH",
                detail = "副屏 displayId 未就绪，无法把安装/卸载界面路由到副屏"
            )
        }

        val options = launchOnVscreenOptions(request.vscreenDisplayId)
        return when (request.action) {
            VScreenPackageAction.INSTALL_APK -> install(request, options)
            VScreenPackageAction.UNINSTALL_PACKAGE -> uninstall(request, options)
        }
    }

    private fun install(request: VScreenChannelRequest, options: ActivityOptions?): VScreenChannelResult {
        val apk = request.cachedApk
            ?: return VScreenChannelResult.Failed(backend, "INSTALL_FAILED", "缺少待安装 APK 缓存文件")
        if (!apk.isFile || !apk.canRead()) {
            return VScreenChannelResult.Failed(backend, "INSTALL_FAILED", "APK 文件不存在或不可读：${apk.name}")
        }

        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        }.getOrNull() ?: return VScreenChannelResult.Failed(
            backend, "INSTALL_FAILED", "无法为缓存 APK 生成 FileProvider 授权 URI"
        )

        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, ApkInstaller.APK_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

        return runCatching {
            context.startActivity(intent, options?.toBundle())
            VScreenChannelResult.Started(
                backend,
                "系统安装器已路由到副屏 displayId=${request.vscreenDisplayId}，等待用户确认"
            )
        }.getOrElse {
            VScreenChannelResult.Failed(backend, "INSTALL_FAILED", "拉起系统安装器失败：${it.message}")
        }
    }

    private fun uninstall(request: VScreenChannelRequest, options: ActivityOptions?): VScreenChannelResult {
        val intent = Intent(Intent.ACTION_DELETE)
            .setData(Uri.parse("package:${request.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        return runCatching {
            context.startActivity(intent, options?.toBundle())
            VScreenChannelResult.Started(
                backend,
                "系统卸载器已路由到副屏 displayId=${request.vscreenDisplayId}，等待用户确认"
            )
        }.getOrElse {
            VScreenChannelResult.Failed(backend, "UNINSTALL_FAILED", "拉起系统卸载器失败：${it.message}")
        }
    }

    /**
     * 构造把 Activity 送到副屏的 [ActivityOptions]。
     *
     * minSdk 26，`setLaunchDisplayId` 自 API 26 起可用；保留版本分支以便后续在更低兼容层扩展。
     * 若系统安装器最终落点回到主屏（由上层任务观察层校验），应上报 `DISPLAY_MISMATCH`。
     */
    private fun launchOnVscreenOptions(vscreenDisplayId: Int): ActivityOptions? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return ActivityOptions.makeBasic().apply {
            runCatching { setLaunchDisplayId(vscreenDisplayId) }
        }
    }
}
