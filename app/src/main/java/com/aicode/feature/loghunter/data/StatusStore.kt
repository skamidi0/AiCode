package com.aicode.feature.loghunter.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Hook 进程上报的运行状态：注入了多少类/方法、写了多少条、日志文件在哪、是否正在记录。 */
object StatusStore {

    private const val STALE_MS = 15_000L

    private fun root(ctx: Context): File = File(ctx.filesDir, "status").apply { mkdirs() }

    fun save(ctx: Context, pkg: String, json: String) {
        try {
            File(root(ctx), "$pkg.json").writeText(json)
        } catch (_: Throwable) {
        }
    }

    fun load(ctx: Context, pkg: String): JSONObject? {
        return try {
            val f = File(root(ctx), "$pkg.json")
            if (!f.exists()) return null
            JSONObject(f.readText())
        } catch (_: Throwable) {
            null
        }
    }

    fun all(ctx: Context): List<Pair<String, JSONObject>> {
        val out = ArrayList<Pair<String, JSONObject>>()
        root(ctx).listFiles()?.forEach { f ->
            try {
                out.add(f.name.removeSuffix(".json") to JSONObject(f.readText()))
            } catch (_: Throwable) {
            }
        }
        return out.sortedByDescending { it.second.optLong("t", 0L) }
    }

    /** 是否在上报窗口内（说明目标进程还活着并在记录） */
    fun alive(o: JSONObject): Boolean = System.currentTimeMillis() - o.optLong("t", 0L) < STALE_MS

    fun clear(ctx: Context) {
        try {
            root(ctx).deleteRecursively()
        } catch (_: Throwable) {
        }
    }
}
