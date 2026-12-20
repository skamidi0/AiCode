package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.LogRecord

/**
 * so 模块快照（2.3 新增）：周期性读 `/proc/self/maps`，与上一份快照对比，
 * 把**新加载**（含 native 直接 dlopen、[SoWatcher] 抓不到的路径）与**已消失**的 so 记入日志。
 *
 * 首次快照静默收集——进程刚启动时已有上百个系统库，全部打出来没有意义。
 * 系统库默认由 `Profile.soExclude` 排除，用户可增删。
 */
internal object ModuleMap {

    internal data class Mod(val path: String, val base: Long, val size: Long) {
        val name: String get() = path.substringAfterLast('/')
    }

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        running = true
        val t = Thread({
            var prev = snapshot()
            while (true) {
                try {
                    val ms = HookEnv.profile.soScanMs.toLong()
                    if (ms <= 0) {
                        // 用户关掉了周期扫描：保持线程存活但不动作，配置热更新后可恢复
                        Thread.sleep(2000)
                        prev = snapshot()
                        continue
                    }
                    Thread.sleep(ms)
                    val p = HookEnv.profile
                    if (!p.soLog) {
                        prev = snapshot()
                        continue
                    }
                    SoExcl.sync(p)
                    val cur = snapshot().filter { SoExcl.allow(it.name) }
                    val prevPaths = prev.map { it.path }.toSet()
                    val curPaths = cur.map { it.path }.toSet()
                    cur.filter { it.path !in prevPaths }.forEach { m ->
                        LogEngine.submit(
                            LogRecord(
                                kind = "SO",
                                channel = com.aicode.feature.loghunter.common.Const.CHANNEL_SO,
                                className = "so://${m.name}",
                                methodName = "appear",
                                params = m.path,
                                result = "${m.size / 1024}KB @0x${java.lang.Long.toHexString(m.base)}",
                                level = "D"
                            )
                        )
                    }
                    prev.filter { it.path !in curPaths }.forEach { m ->
                        LogEngine.submit(
                            LogRecord(
                                kind = "SO",
                                channel = com.aicode.feature.loghunter.common.Const.CHANNEL_SO,
                                className = "so://${m.name}",
                                methodName = "disappear",
                                params = m.path,
                                level = "D"
                            )
                        )
                    }
                    prev = cur
                } catch (_: Throwable) {
                    // 任何异常都不允许影响目标应用
                    try {
                        Thread.sleep(3000)
                    } catch (_: Throwable) {
                    }
                }
            }
        }, "日志猎手-so快照")
        t.isDaemon = true
        t.start()
    }

    /** 读 /proc/self/maps，按路径聚合可执行 so 段（基址 + 总跨度） */
    fun snapshot(): List<Mod> {
        val out = LinkedHashMap<String, LongArray>()
        try {
            java.io.BufferedReader(java.io.FileReader("/proc/self/maps")).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (!line.endsWith(".so")) continue
                    // 格式：start-end perms offset dev inode path
                    val sp = line.indexOf(' ')
                    if (sp <= 0) continue
                    val dash = line.indexOf('-')
                    if (dash <= 0 || dash > sp) continue
                    val start = line.substring(0, dash).toLong(16)
                    val end = line.substring(dash + 1, sp).toLong(16)
                    val perms = line.substring(sp + 1, sp + 5)
                    if (perms.length < 4 || perms[2] != 'x') continue // 只要可执行段
                    val path = line.substringAfterLast(' ').trim()
                    if (path.isEmpty() || !path.endsWith(".so")) continue
                    val acc = out.getOrPut(path) { longArrayOf(start, 0L) }
                    acc[1] = maxOf(acc[1], end - acc[0])
                }
            }
        } catch (_: Throwable) {
        }
        return out.entries.map { (path, v) -> Mod(path, v[0], v[1]) }
            .sortedBy { it.base }
    }
}
