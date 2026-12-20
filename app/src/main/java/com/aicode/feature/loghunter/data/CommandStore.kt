package com.aicode.feature.loghunter.data

import org.json.JSONArray
import org.json.JSONObject

/** 主程序下发给 Hook 进程的命令队列（开始/停止/显示面板/刷新配置…）。 */
object CommandStore {

    private val lock = Any()
    private val queue = LinkedHashMap<String, MutableList<Pair<String, String>>>()

    fun push(pkg: String, cmd: String, arg: String = "") {
        synchronized(lock) {
            val list = queue[pkg] ?: ArrayList<Pair<String, String>>().also { queue[pkg] = it }
            list.add(cmd to arg)
            if (list.size > 30) list.removeAt(0)
        }
    }

    fun pushAll(cmd: String, arg: String = "") {
        synchronized(lock) {
            queue.keys.toList().forEach { push(it, cmd, arg) }
            // 也给尚未上报过的应用（用包名占位）预留：主程序单独 push 时已带包名
        }
    }

    /** 取出并清空某个应用的命令，返回 JSON 数组文本 */
    fun poll(pkg: String): String {
        val list = synchronized(lock) {
            val l = queue[pkg] ?: return "[]"
            queue.remove(pkg)
            l
        }
        val arr = JSONArray()
        list.forEach { (c, a) ->
            arr.put(JSONObject().apply {
                put("c", c)
                put("a", a)
            })
        }
        return arr.toString()
    }

    fun pending(pkg: String): Int = synchronized(lock) { queue[pkg]?.size ?: 0 }
}
