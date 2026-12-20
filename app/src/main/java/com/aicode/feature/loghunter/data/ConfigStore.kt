package com.aicode.feature.loghunter.data

import android.content.Context
import com.aicode.feature.loghunter.common.AppLog
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.GlobalConfig
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.hook.MediaStoreIo
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** 主程序配置仓库：改动后立即写入 SharedPreferences，并同步一份到下载目录供 Hook 进程降级读取。 */
object ConfigStore {

    private lateinit var app: Context
    private var cache: GlobalConfig = GlobalConfig.default()

    private val prefs by lazy { app.getSharedPreferences(Const.PREF_MAIN, Context.MODE_PRIVATE) }

    /**
     * 配置写盘专用后台线程。
     * 历史缺陷（用户实测「有时候会卡死」）：[save] 里的 [mirror] 走 MediaStore
     * （ContentResolver 插入 + 流写），慢时几十到几百毫秒，勾选作用域复选框、
     * 拨动设置滑杆都会在主线程上卡住。现在镜像放后台，主线程只做内存与
     * SharedPreferences.apply（异步落盘）。
     */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "日志猎手-配置IO").apply { isDaemon = true }
    }

    fun init(context: Context) {
        app = context.applicationContext
        val json = prefs.getString(Const.KEY_CONFIG, null)
        cache = if (json.isNullOrBlank()) {
            GlobalConfig.default()
        } else {
            try {
                GlobalConfig.fromJson(JSONObject(json))
            } catch (t: Throwable) {
                AppLog.e("配置读取失败，已回退默认配置", t)
                GlobalConfig.default()
            }
        }
        if (cache.token.isBlank()) {
            cache.token = UUID.randomUUID().toString().replace("-", "").take(Const.TOKEN_COUNT)
            save()
        }
    }

    fun get(): GlobalConfig = cache

    /** 修改配置（直接对缓存对象操作，之后统一保存） */
    fun update(block: (GlobalConfig) -> Unit) {
        block(cache)
        save()
    }

    fun save() {
        cache.updatedAt = System.currentTimeMillis()
        runCatching {
            prefs.edit().putString(Const.KEY_CONFIG, cache.toJson().toString()).apply()
        }.onFailure { AppLog.e("配置写入 SharedPreferences 失败", it) }
        io.execute { mirror() }
    }

    fun reset() {
        cache = GlobalConfig.default()
        cache.token = UUID.randomUUID().toString().replace("-", "").take(Const.TOKEN_COUNT)
        save()
    }

    /** 同步配置到「下载/日志猎手/配置同步.json」，虚拟分身内也能读到（后台线程执行） */
    fun mirror() {
        try {
            MediaStoreIo.create(app, Const.MIRROR_ROOT, Const.MIRROR_CONFIG_NAME, cache.toJson().toString(2))
        } catch (t: Throwable) {
            AppLog.e("配置镜像到下载目录失败（分身内可能读不到配置）", t)
        }
    }

    fun importJson(text: String): Boolean = try {
        cache = GlobalConfig.fromJson(JSONObject(text))
        save()
        true
    } catch (t: Throwable) {
        AppLog.e("导入配置 JSON 失败", t)
        false
    }

    fun exportJson(): String = cache.toJson().toString(2)

    fun setScope(pkg: String, enabled: Boolean) {
        if (enabled) {
            if (!cache.scopes.containsKey(pkg)) {
                // P1-9 修复：旧实现 defaultProfile.copy() 是 data class 浅拷贝，
                // 与默认配置共享 unpackMethods/rulePacks 等集合实例，
                // 之后任何「原地增删」都会污染默认配置与全部其他应用配置。改深拷贝。
                cache.scopes[pkg] = Profile.deepCopy(cache.defaultProfile)
            }
        } else {
            cache.scopes.remove(pkg)
        }
        save()
    }

    fun isSelected(pkg: String): Boolean = cache.scopes.containsKey(pkg)

    fun profileOf(pkg: String): Profile = cache.scopes[pkg] ?: cache.defaultProfile

    fun selectedPackages(): List<String> = cache.scopes.keys.toList()
}
