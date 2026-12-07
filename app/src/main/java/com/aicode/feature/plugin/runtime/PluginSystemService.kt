package com.aicode.feature.plugin.runtime

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.webkit.CookieManager
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.tool.browser.BrowserManager
import com.aicode.feature.browser.domain.BrowserOpenRequest
import com.aicode.feature.browser.domain.BrowserOpenRequestBus
import com.aicode.feature.plugin.domain.PluginHostException
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.overlay.AppForegroundMonitor
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 插件可用的宿主系统能力：剪贴板、系统分享、打开链接、宿主 App 信息与日志。
 *
 * 每个入口都以插件启用为前提（停用/损坏的插件不能借用宿主身份操作系统），参数校验在切主线程之前完成，
 * 失败统一抛 [PluginHostException]，code 稳定：`PLUGIN_INACTIVE`、`PARAM_INVALID`、`TOO_LARGE`、
 * `NO_ACTIVITY`、`SERVICE_UNAVAILABLE`、`APP_INFO_UNAVAILABLE`。
 *
 * 剪贴板与 Intent 都在主线程执行：剪贴板服务与 `startActivity` 都面向 UI，放主线程避免跨线程的时序问题。
 */
@Singleton
class PluginSystemService @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pluginManager: PluginManager,
    private val foreground: AppForegroundMonitor,
    private val browserOpenBus: BrowserOpenRequestBus,
    private val browserManager: BrowserManager
) {

    /** 读取剪贴板第一条文本；剪贴板为空（或内容不是文本）时返回空串。 */
    suspend fun clipboardRead(pluginId: String): JsonElement {
        ensureActive(pluginId)
        return withContext(Dispatchers.Main) {
            val clip = clipboard().primaryClip
            val text = if (clip == null || clip.itemCount == 0) {
                ""
            } else {
                clip.getItemAt(0).text?.toString().orEmpty()
            }
            if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_BYTES) {
                throw PluginHostException("TOO_LARGE", "clipboard text too large")
            }
            buildJsonObject { put("text", text) }
        }
    }

    /** 写入剪贴板。即使在后台也允许写。 */
    suspend fun clipboardWrite(pluginId: String, text: String): JsonElement {
        ensureActive(pluginId)
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_BYTES) {
            throw PluginHostException("TOO_LARGE", "clipboard text too large")
        }
        return withContext(Dispatchers.Main) {
            clipboard().setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            buildJsonObject { put("ok", true) }
        }
    }

    /** 拉起系统分享面板；[title] 非空时同时用作选择器标题与分享主题。 */
    suspend fun shareText(pluginId: String, text: String, title: String? = null): JsonElement {
        ensureActive(pluginId)
        if (text.length > MAX_SHARE_CHARS) {
            throw PluginHostException("TOO_LARGE", "share text too long")
        }
        val subject = title?.trim()?.takeIf { it.isNotEmpty() }
        withContext(Dispatchers.Main) {
            val chooser = Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    if (subject != null) putExtra(Intent.EXTRA_SUBJECT, subject)
                },
                subject
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(chooser)
            } catch (e: ActivityNotFoundException) {
                throw PluginHostException("NO_ACTIVITY", "no activity to handle share")
            }
        }
        return ok()
    }

    /** 用系统浏览器或其他已注册的 App 打开 http/https 链接。 */
    suspend fun openUrl(pluginId: String, url: String): JsonElement {
        ensureActive(pluginId)
        val target = requireHttpUrl(url)
        withContext(Dispatchers.Main) {
            try {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(target))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: ActivityNotFoundException) {
                throw PluginHostException("NO_ACTIVITY", "no activity to open url")
            }
        }
        return ok()
    }

    /** 在 App 内置浏览器中打开参数里的登录页，并由 MainActivity 展示悬浮浏览器窗口。 */
    suspend fun openBrowser(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val target = requireHttpUrl(readBrowserUrl(params))
        if (!browserOpenBus.isAttached) {
            throw PluginHostException(
                "BROWSER_UI_UNAVAILABLE",
                "browser panel UI is not attached; open the chat page first"
            )
        }

        val tabId = withContext(Dispatchers.Main) {
            browserManager.navigate(target)
            browserManager.getActiveTabId()
        }

        val accepted = browserOpenBus.submit(BrowserOpenRequest.Open(url = target))
        if (!accepted) {
            throw PluginHostException("BROWSER_UI_UNAVAILABLE", "browser panel rejected the request")
        }

        FileLogger.i("plugin:$pluginId", "opened built-in browser tab=$tabId url=$target")
        return buildJsonObject {
            put("ok", true)
            put("tabId", tabId)
            put("url", target)
        }
    }

    /** 读取内置浏览器当前标签页对应域名的 Cookie，并可选读取登录相关 Storage。 */
    suspend fun browserCookies(
        pluginId: String,
        params: JsonObject
    ): JsonElement {
        ensureActive(pluginId)
        val target = requireHttpUrl(readBrowserUrl(params))
        val includeLocalStorage = (params["includeLocalStorage"] as? JsonPrimitive)?.booleanOrNull ?: true
        val tabId = (params["tabId"] as? JsonPrimitive)?.contentOrNull
        val cookieManager = CookieManager.getInstance()

        val cookie = withContext(Dispatchers.IO) {
            cookieManager.flush()
            cookieManager.getCookie(target).orEmpty()
        }

        val storage = if (includeLocalStorage) {
            withContext(Dispatchers.Main) {
                val script = """
                    (function(){
                      try {
                        var out = { ls: {}, ss: {} };
                        for (var i = 0; i < localStorage.length; i++) {
                          var k = localStorage.key(i);
                          if (/token|session|auth|login|passport|uid|user|ticket|sid/i.test(k)) {
                            out.ls[k] = (localStorage.getItem(k) || '').slice(0, 600);
                          }
                        }
                        for (var j = 0; j < sessionStorage.length; j++) {
                          var k2 = sessionStorage.key(j);
                          if (/token|session|auth|login|uid|ticket/i.test(k2)) {
                            out.ss[k2] = (sessionStorage.getItem(k2) || '').slice(0, 600);
                          }
                        }
                        return JSON.stringify(out);
                      } catch (e) { return '{}'; }
                    })()
                """.trimIndent()
                browserManager.evaluateJavaScript(script, tabId)
            }
        } else null

        FileLogger.i("plugin:$pluginId", "read browser cookies url=$target storage=$includeLocalStorage")
        return buildJsonObject {
            put("ok", true)
            put("url", target)
            put("cookie", cookie)
            if (storage != null) put("storage", storage)
        }
    }

    private fun readBrowserUrl(params: JsonObject): String {
        val keys = listOf("url", "targetUrl", "loginUrl", "link", "href", "target")
        for (key in keys) {
            val raw = (params[key] as? JsonPrimitive)?.contentOrNull
            if (!raw.isNullOrBlank()) return raw.trim()
        }
        throw PluginHostException("PARAM_INVALID", "browser url parameter missing")
    }

    /** 宿主 App 的包名、版本、系统 API 级别、界面语言与前后台状态。 */
    suspend fun appInfo(pluginId: String): JsonElement {
        ensureActive(pluginId)
        val info = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            throw PluginHostException("APP_INFO_UNAVAILABLE", "cannot read host package info")
        }
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return buildJsonObject {
            put("packageName", context.packageName)
            put("versionName", info.versionName.orEmpty())
            put("versionCode", versionCode)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("languageTag", Locale.getDefault().toLanguageTag())
            put("isForeground", foreground.current())
        }
    }

    /** 写一行宿主日志；[tag] 缺省为 `plugin:<pluginId>`，便于按插件过滤。 */
    suspend fun log(pluginId: String, level: String, message: String, tag: String? = null): JsonElement {
        ensureActive(pluginId)
        if (message.length > MAX_LOG_MESSAGE_CHARS) {
            throw PluginHostException("TOO_LARGE", "log message too long")
        }
        val logTag = when {
            tag.isNullOrEmpty() -> DEFAULT_TAG_PREFIX + pluginId
            tag.length > MAX_LOG_TAG_CHARS -> throw PluginHostException("PARAM_INVALID", "log tag too long")
            else -> tag
        }
        when (level) {
            "debug" -> FileLogger.d(logTag, message)
            "info" -> FileLogger.i(logTag, message)
            "warn" -> FileLogger.w(logTag, message)
            "error" -> FileLogger.e(logTag, message)
            else -> throw PluginHostException("PARAM_INVALID", "unknown log level: $level")
        }
        return ok()
    }

    private fun ensureActive(pluginId: String) {
        pluginManager.ensureLoaded()
        pluginManager.plugins.value.firstOrNull { it.id == pluginId && it.isActive }
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
    }

    private fun clipboard(): ClipboardManager =
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?: throw PluginHostException("SERVICE_UNAVAILABLE", "clipboard service unavailable")

    /** 只放行 http/https；URI 解析失败、缺 scheme 或没有 authority 都算参数非法。 */
    private fun requireHttpUrl(url: String): String {
        if (url.length > MAX_URL_CHARS) throw PluginHostException("TOO_LARGE", "url too long")
        val parsed = try {
            URI(url)
        } catch (e: URISyntaxException) {
            throw PluginHostException("PARAM_INVALID", "invalid url")
        }
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw PluginHostException("PARAM_INVALID", "only http/https urls are allowed")
        }
        if (parsed.rawAuthority.isNullOrEmpty()) {
            throw PluginHostException("PARAM_INVALID", "url has no host")
        }
        return url
    }

    private fun ok(): JsonElement = buildJsonObject { put("ok", true) }

    private companion object {
        const val CLIP_LABEL = "text"
        const val MAX_CLIPBOARD_BYTES = 1024 * 1024
        const val MAX_SHARE_CHARS = 100_000
        const val MAX_URL_CHARS = 4096
        const val MAX_LOG_MESSAGE_CHARS = 2000
        const val MAX_LOG_TAG_CHARS = 64
        const val DEFAULT_TAG_PREFIX = "plugin:"
    }
}
