package com.aicode.feature.loghunter.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.aicode.feature.loghunter.common.Const
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主程序与 Hook 进程之间的桥。
 * - 读取配置：Hook 进程在拿不到 XSharedPreferences 时（虚拟分身常见）来这里取配置；
 * - 推送日志：Hook 进程把日志批量推回主程序，主程序即可实时查看，无需任何权限。
 *
 * 安全说明（2.3 修复 P1-3 / 3.0 加固 S-4）：
 * · CONFIG 会返回含通信令牌的完整配置，而分身环境下 Hook 进程首次取配置时
 *   还没有令牌（这是刚需，不能一刀切要求令牌）。
 * · 3.0 起：**外部 uid 且未出示有效令牌的 CONFIG 调用，返回的配置会抹掉 token 字段**，
 *   令牌不再随配置外泄；对无令牌调用仍保留 uid 频率限制作为第二道闸。
 * · Hook 进程拿到抹 token 的配置后会自生成本地令牌（ensureToken），
 *   实时桥接降级为退避重试，文件输出不受影响，日志不丢。
 */
class BridgeProvider : ContentProvider() {

    /** uid -> 上次无令牌调用 CONFIG 的时间；uid -> 连续调用计数 */
    private val configCallAt = HashMap<Int, Long>()
    private val configCallHits = HashMap<Int, Int>()

    /** 单个 jsonl 日志文件上限（超出即轮转），防止目标应用长期运行把磁盘写满 */
    private val jsonlMaxBytes = 8L * 1024 * 1024

    /** 单次 receive 最多接受的记录条数，防止恶意超大 payload */
    private val receiveMaxRecords = 5000

    /** 目录名安全字符（包名 / unknown） */
    private val dirNameRegex = Regex("^[A-Za-z0-9_.\\-]{1,128}$")

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            Const.BRIDGE_METHOD_CONFIG -> {
                // P1-3：调用方 uid 频率限制（详见类注释）
                if (!configCallAllowed()) {
                    Bundle()
                } else {
                    val store = ConfigStore.get()
                    val callerToken = extras?.getString(Const.BRIDGE_KEY_TOKEN)
                    val trusted = android.os.Binder.getCallingUid() == android.os.Process.myUid() ||
                            (!callerToken.isNullOrBlank() && callerToken == store.token)
                    val json = if (trusted) {
                        store.toJson().toString()
                    } else {
                        // S-4：外部且无有效令牌 → 抹掉 token 再返回
                        store.toJson().apply { remove("token") }.toString()
                    }
                    Bundle().apply { putString(Const.BRIDGE_KEY_JSON, json) }
                }
            }
            Const.BRIDGE_METHOD_PING -> Bundle().apply {
                putString(Const.BRIDGE_KEY_JSON, "主程序在线 · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
            }
            Const.BRIDGE_METHOD_LOGS -> {
                val token = extras?.getString(Const.BRIDGE_KEY_TOKEN)
                val json = extras?.getString(Const.BRIDGE_KEY_JSON)
                receive(arg, token, json)
                Bundle()
            }
            Const.BRIDGE_METHOD_STATUS -> {
                val token = extras?.getString(Const.BRIDGE_KEY_TOKEN)
                val json = extras?.getString(Const.BRIDGE_KEY_JSON)
                if (!token.isNullOrBlank() && token == ConfigStore.get().token && !json.isNullOrBlank()) {
                    val c = context
                    if (c != null) {
                        val obj = JSONObject(json)
                        val p = obj.optString("pkg", arg ?: "unknown")
                        StatusStore.save(c, p, json)
                        Notify.onStatus(c, p, obj)
                    }
                }
                Bundle()
            }
            Const.BRIDGE_METHOD_COMMAND -> {
                val token = extras?.getString(Const.BRIDGE_KEY_TOKEN)
                val ok = !token.isNullOrBlank() && token == ConfigStore.get().token
                Bundle().apply {
                    putString(Const.BRIDGE_KEY_JSON, if (ok) CommandStore.poll(arg ?: "") else "[]")
                }
            }
            else -> null
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        val token = values?.getAsString(Const.BRIDGE_KEY_TOKEN)
        val json = values?.getAsString(Const.BRIDGE_KEY_JSON)
        receive(uri.lastPathSegment, token, json)
        return uri
    }

    /**
     * P1-3：无令牌 CONFIG 调用的频率控制。
     * 自家进程（含主程序与同 uid 的组件）直接放行；
     * 外部 uid 首次放行，之后按「2 秒 × 连续调用次数」递增拉长间隔，形成软限额。
     */
    private fun configCallAllowed(): Boolean {
        val uid = android.os.Binder.getCallingUid()
        if (uid == android.os.Process.myUid()) return true
        val now = System.currentTimeMillis()
        synchronized(configCallAt) {
            if (configCallAt.size > 64) {
                configCallAt.clear()
                configCallHits.clear()
            }
            val last = configCallAt[uid]
            val hits = (configCallHits[uid] ?: 0)
            if (last != null && now - last < 2000L * (hits + 1)) {
                configCallHits[uid] = hits + 1
                return false
            }
            configCallAt[uid] = now
            configCallHits[uid] = hits + 1
            return true
        }
    }

    private fun receive(pkg: String?, token: String?, json: String?) {
        val ctx = context ?: return
        if (token.isNullOrBlank() || json.isNullOrBlank()) return
        if (token != ConfigStore.get().token) return
        // 路径清洗：包名只允许安全字符，杜绝 ../ 穿越写出目录
        val safePkg = pkg?.takeIf { dirNameRegex.matches(it) } ?: "unknown"
        try {
            val arr = JSONArray(json)
            val limit = minOf(arr.length(), receiveMaxRecords)
            val sb = StringBuilder()
            var i = 0
            while (i < limit) {
                val obj = arr.optJSONObject(i)
                if (obj != null) sb.append(obj.toString()).append('\n')
                i++
            }
            if (sb.isEmpty()) return
            val dir = File(ctx.filesDir, "bridge/$safePkg")
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "${SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())}.jsonl")
            // 轮转：单文件超限时旧文件让位，防止无限增长写满磁盘
            if (f.exists() && f.length() > jsonlMaxBytes) {
                val old = File(dir, f.name + ".1")
                if (old.exists()) old.delete()
                f.renameTo(old)
            }
            f.appendText(sb.toString())
        } catch (_: Throwable) {
        }
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.loghunter.bridge"

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
