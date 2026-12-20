package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.Profile
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Flutter 全栈式检测与适配（3.0 高级功能「运行时插入」的组成）。
 *
 * Flutter 应用的业务逻辑主要在 Dart 侧，Java 层只是壳：
 * ① **检测**：读 /proc/self/maps 找 libflutter.so（或等 loadLibrary 时机），
 *    命中即判定为 Flutter 应用并记录一条日志；
 * ② **适配（Java 侧）**：hook `io.flutter.plugin.common.MethodChannel.invokeMethod`，
 *    抓住 Java↔Dart 桥的全部调用（方法名 + 参数），这是 Flutter 应用最重要的
 *    行为轨迹；Dart 侧 print/debugPrint 走 logcat 的 "flutter" 标签，
 *    由已有的 LogcatSink 一并捕获，两者拼出完整调用栈；
 * ③ **dump（Dart 资产）**：定位 libapp.so（Dart AOT 快照，等于「dex 的角色」），
 *    保存到「脱壳产出」目录并镜像到下载目录，供静态分析使用。
 *
 * 3.0.1 修正（用户实测反馈：「模块诊断说是 Flutter 软件，实际根本不是，关了也没用」）：
 * · **判定从严**：libapp.so 不是 Flutter 专利——很多原生应用也叫这个名字。
 *   dump 前必须复核 maps 里确有 libflutter.so，否则按非 Flutter 应用处理，
 *   既不再误判，也避免白读一个大 so 把设备拖卡；
 * · **流式落盘**：so 文件按 1MB 分块拷贝，不再 readBytes() 整读进内存；
 * · **开关即时生效**：配置里关闭后 [stop] 立即停掉 dump 计划与桥接记录，
 *   诊断里写清楚「已停止」，不再给用户「关了没用」的观感；
 * · **体积上限**：超过上限的 so 跳过并说明原因。
 *
 * 所有 Hook 都包在 runCatching 里：非 Flutter 应用挂不上静默失败即可，
 * 绝不影响目标应用正常运行。
 */
object FlutterWatch {

    @Volatile
    var installed: Boolean = false
        private set

    /** 当前应用是否被判定为 Flutter 应用（maps 里见到 libflutter.so） */
    @Volatile
    var isFlutterApp: Boolean = false
        private set

    /**
     * 配置关闭后置位：停掉 dump 计划、桥接回调直接短路。
     * Xposed 已挂载的钩子无法干净卸载，靠这个标志让它立刻变成空转。
     */
    @Volatile
    var stopped: Boolean = false
        private set

    /** dump 计划取消标志（唤醒睡眠中的 dump 线程） */
    @Volatile
    private var dumpCancelled = false

    /** 已 dump 的 so 名（去重）。P2-8 修复：dump 计划线程与 maps 扫描线程并发 add/contains，
     * 普通 HashSet 会被写坏，改并发集合 */
    private val dumped = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** MethodChannel 桥调用计数 */
    @Volatile
    var bridgeCalls: Int = 0
        private set

    /** 单个 so 的体积上限：超过就跳过（防读超大文件把设备拖卡） */
    private const val MAX_DUMP_SO_BYTES = 128L * 1024 * 1024

    fun install(env: TargetEnv, p: Profile) {
        if (installed || stopped) return
        installed = true
        // ① 检测：先看 maps（应用启动早期可能还没加载，稍后 dump 前再复核一次）
        if (detectFromMaps()) {
            HookEnv.diag("Flutter 适配：检测到 libflutter.so，判定为 Flutter 应用")
            LogEngine.submit(
                LogRecord(
                    level = "I", kind = "FLUTTER",
                    className = "flutter://detect",
                    methodName = "检测到 Flutter 应用",
                    params = Const.FLUTTER_SO,
                    result = "已启用 Java↔Dart 桥记录"
                ),
                force = true
            )
        } else {
            HookEnv.diag("Flutter 适配：已挂载（启动早期未看到 libflutter.so，将按 maps 复核后再决定是否 dump）")
        }
        // ② Java↔Dart 桥
        val hooked = hookMethodChannel(env)
        HookEnv.diag("Flutter 适配：MethodChannel 桥接钩子挂载=${if (hooked) "成功" else "失败（可能非 Flutter 应用）"}")
        // ③ libapp.so 快照：等引擎初始化完再 dump（dump 前会复核 libflutter.so）
        scheduleAppSoDump()
    }

    /**
     * 配置里关闭「Flutter 适配」时调用：立即停止 dump 与桥接记录。
     * 已装上的钩子重启目标应用后才完全移除，这里先让它立刻空转。
     */
    fun stop() {
        if (!installed || stopped) return
        stopped = true
        dumpCancelled = true
        HookEnv.diag("Flutter 适配：已在配置中关闭 → 已停止 libapp.so dump 与 MethodChannel 桥记录（已挂载的钩子需重启目标应用才完全移除）")
    }

    /**
     * 配置里重新开启时调用（仅本进程已装过）：恢复桥记录并补排一次 dump。
     * 没装过（全新进程 / 首次开启）走 [install]，不经过这里。
     */
    fun resume() {
        if (!installed || !stopped) return
        stopped = false
        dumpCancelled = false
        HookEnv.diag("Flutter 适配：已在配置中重新开启，已恢复 MethodChannel 桥记录，并补排一次 libapp.so dump")
        scheduleAppSoDump()
    }

    // ===== ① 检测 =====

    /** 读 /proc/self/maps 判断 libflutter.so 是否已加载（命中即置 isFlutterApp）
     *  P3-3 修复：旧实现 line.endsWith("libflutter.so") 会命中 "mylibflutter.so"
     *  之类同名后缀库，造成误判；按 "/libflutter.so" 路径段精确匹配 */
    fun detectFromMaps(): Boolean {
        return try {
            java.io.BufferedReader(java.io.FileReader("/proc/self/maps")).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.contains("/${Const.FLUTTER_SO}")) {
                        isFlutterApp = true
                        return true
                    }
                }
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    // ===== ② Java↔Dart 桥 =====

    /**
     * P1-7 修复：2 参 invokeMethod(String, Object) 只是 convenience 重载，
     * 现代 Flutter 的主流调用方式是 3 参 invokeMethod(String, Object, Result)，
     * 大量插件直调 3 参版本——旧实现只挂 2 参，这些调用全部漏记。
     *
     * 委托去重：新版 Flutter 的 2 参实现内部会转调 3 参，两个钩子都会触发，
     * 不处理会重复记录。用线程本地标记识别「本次 2 参调用转调了 3 参」：
     * 3 参命中即由它记录，2 参见到标记后跳过；万一某版本 2 参不转调，
     * 2 参仍能独立记录，两条路径都不漏。
     */
    private val inTwoArg = ThreadLocal.withInitial { false }
    private val threeArgRecorded = ThreadLocal.withInitial { false }

    private fun hookMethodChannel(env: TargetEnv): Boolean {
        val ok2 = Hookers.hookByName(
            Const.FLUTTER_METHOD_CHANNEL, env.classLoader,
            object : HookCallback() {
                override fun before(param: HookParam) {
                    if (stopped) return
                    inTwoArg.set(true)
                    threeArgRecorded.set(false)
                }

                override fun after(param: HookParam) {
                    if (stopped) return
                    val delegated = threeArgRecorded.get()
                    inTwoArg.set(false)
                    threeArgRecorded.set(false)
                    // 已由转调的 3 参钩子记录过 → 跳过，避免同一次调用记两条
                    if (delegated) return
                    runCatching { recordBridgeCall(param) }
                }
            },
            "invokeMethod", String::class.java, Any::class.java
        )
        // 3 参版本：Result 是回调参数，只记录「有待回调」，不展开其内容
        val resultCls = runCatching {
            env.classLoader.loadClass("io.flutter.plugin.common.MethodChannel\$Result")
        }.getOrNull()
        var ok3 = false
        if (resultCls != null) {
            ok3 = Hookers.hookByName(
                Const.FLUTTER_METHOD_CHANNEL, env.classLoader,
                object : HookCallback() {
                    override fun after(param: HookParam) {
                        if (stopped) return
                        // 本次调用来自 2 参重载的转调 → 由 3 参负责记录
                        if (inTwoArg.get()) threeArgRecorded.set(true)
                        runCatching { recordBridgeCall(param) }
                    }
                },
                "invokeMethod", String::class.java, Any::class.java, resultCls
            )
        }
        HookEnv.diag(
            "Flutter 适配：invokeMethod 钩子 2参=$ok2 / 3参=$ok3" +
                    "（Result 类${if (resultCls == null) "不存在（可能非 Flutter 应用）" else "已加载"}）"
        )
        return ok2 || ok3
    }

    /** 记录一次 Java↔Dart 桥调用（方法名 + 参数摘要 + 通道名） */
    private fun recordBridgeCall(param: HookParam) {
        val args = param.args ?: return
        val method = args.getOrNull(0) as? String ?: return
        val arg = args.getOrNull(1)
        val channel = channelName(param.thisObject)
        bridgeCalls++
        LogEngine.submit(
            LogRecord(
                level = "D", kind = "FLUTTER",
                className = "flutter://$channel",
                methodName = method,
                params = brief(arg),
                result = if (param.hasThrowable) "异常: ${param.throwable}" else "ok"
            )
        )
    }

    /** 反射读 MethodChannel.name（公开字段，各版本都在） */
    private fun channelName(ch: Any?): String {
        if (ch == null) return "?"
        return try {
            val f = ch.javaClass.getField("name")
            (f.get(ch) as? String)?.takeIf { it.isNotBlank() } ?: "?"
        } catch (_: Throwable) {
            "?"
        }
    }

    /** 参数摘要：只留类型 + 前 120 字符，避免大对象刷屏 */
    private fun brief(arg: Any?): String {
        if (arg == null) return "null"
        val text = runCatching { arg.toString() }.getOrNull() ?: "?"
        val type = arg.javaClass.simpleName
        return "$type(${text.take(120)})"
    }

    // ===== ③ libapp.so 快照 =====

    /** 等引擎初始化（约 25 秒）后 dump 一次 libapp.so */
    private fun scheduleAppSoDump() {
        val t = Thread({
            try {
                Thread.sleep(25_000)
            } catch (_: Throwable) {
            }
            if (dumpCancelled || stopped) return@Thread
            runCatching { dumpAppSoOnce() }
        }, "日志猎手-Flutter").apply { isDaemon = true }
        t.start()
    }

    /** 手动触发一次（悬浮窗「立即脱壳」用）；未安装或已关闭时直接拒绝 */
    fun dumpAppSoNow(): Boolean {
        if (!installed || stopped) return false
        return runCatching { dumpAppSoOnce() }.getOrDefault(false)
    }

    /**
     * 从 maps 里找 libapp.so（Dart AOT 快照），优先按磁盘文件**流式**复制，
     * 读不到再从内存映射 dump（内存里的是重定位后的镜像，同样可用）。
     *
     * 判定从严：只有 maps 复核确有 libflutter.so 才可能是 Flutter 应用。
     * 大量原生应用也自带 libapp.so（与 Flutter 毫无关系），旧版见名就 dump，
     * 既误判「这是 Flutter 软件」，读一个大 so 还可能把设备拖卡。
     */
    private fun dumpAppSoOnce(): Boolean {
        if (stopped) return false
        if (!detectFromMaps()) {
            HookEnv.diag("Flutter 适配：未检测到 libflutter.so，按非 Flutter 应用处理，未 dump libapp.so")
            return false
        }
        val regions = findRegions(Const.FLUTTER_APP_SO)
        if (regions.isEmpty()) {
            HookEnv.diag("Flutter 适配：已确认为 Flutter 应用，但未找到 libapp.so（可能未使用 AOT 快照）")
            return false
        }
        var saved = 0
        for (r in regions) {
            if (stopped) break
            if (r.path in dumped) continue
            dumped.add(r.path)
            val name = r.path.substringAfterLast('/')
            val file = File(r.path)
            val size = if (file.canRead()) runCatching { file.length() }.getOrDefault(-1L) else -1L
            if (size > MAX_DUMP_SO_BYTES) {
                HookEnv.diag("Flutter 适配：$name 体积 ${size / 1024 / 1024}MB 超过 ${MAX_DUMP_SO_BYTES / 1024 / 1024}MB 上限，已跳过（防卡顿）")
                continue
            }
            // 1) 磁盘文件流式复制（最完整，且不整读进内存）
            if (size > 0 && saveSoFile(name, file, "file:${r.path}")) {
                saved++
                continue
            }
            // 2) 兜底：按内存跨度 dump（同样限制体积）
            val span = r.end - r.start
            if (span <= 0 || span > MAX_DUMP_SO_BYTES) continue
            val bytes = readRegion(r.start, r.end) ?: continue
            if (bytes.size < 1024) continue
            saveSo(name, bytes, "mem:0x${java.lang.Long.toHexString(r.start)}")
            saved++
        }
        if (saved > 0) {
            HookEnv.diag("Flutter 适配：已 dump $saved 个 Dart AOT 快照（${Const.FLUTTER_APP_SO}，已复核 libflutter.so 存在）")
        }
        return saved > 0
    }

    private fun unpackDir(): File {
        val ctx = HookEnv.context
        val base = ctx?.getExternalFilesDir(null) ?: ctx?.filesDir ?: File("/sdcard")
        return File(base, "${Const.APP_NAME}/${HookEnv.effPkg()}/file/${Const.DIR_UNPACK}").apply { mkdirs() }
    }

    /** 流式拷贝 so 文件：1MB 分块，全程不把整个文件读进内存 */
    private fun saveSoFile(name: String, file: File, src: String): Boolean {
        val dir = unpackDir()
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.CHINA).format(java.util.Date())
        val fileName = "$stamp-Flutter-$name"
        val f = File(dir, fileName)
        var copied = 0L
        val ok = runCatching {
            file.inputStream().use { inp ->
                FileOutputStream(f).use { out ->
                    val buf = ByteArray(1024 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                    }
                }
            }
            true
        }.getOrDefault(false)
        if (!ok || copied <= 0) {
            runCatching { f.delete() }
            return false
        }
        // 镜像到下载目录（流式，无 Root 也能取走）
        val ctx = HookEnv.context
        if (ctx != null) {
            runCatching {
                MediaStoreIo.createBinaryFile(
                    ctx,
                    "${Const.MIRROR_ROOT}/${HookEnv.effPkg()}/file/${Const.DIR_UNPACK}",
                    fileName, f
                )
            }
        }
        LogEngine.submit(
            LogRecord(
                level = "I", kind = "UNPACK",
                channel = Const.CHANNEL_SO,
                className = "unpack://Flutter",
                methodName = fileName,
                params = "来源: $src",
                result = "${copied / 1024}KB"
            ),
            force = true
        )
        return true
    }

    /** 内存 dump 路径的落盘（数据已在内存里，直接写） */
    private fun saveSo(name: String, bytes: ByteArray, src: String) {
        val dir = unpackDir()
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.CHINA).format(java.util.Date())
        val fileName = "$stamp-Flutter-$name"
        val f = File(dir, fileName)
        runCatching {
            FileOutputStream(f).use { it.write(bytes) }
            val ctx = HookEnv.context
            if (ctx != null) {
                runCatching {
                    MediaStoreIo.createBinary(
                        ctx,
                        "${Const.MIRROR_ROOT}/${HookEnv.effPkg()}/file/${Const.DIR_UNPACK}",
                        fileName, bytes
                    )
                }
            }
            LogEngine.submit(
                LogRecord(
                    level = "I", kind = "UNPACK",
                    channel = Const.CHANNEL_SO,
                    className = "unpack://Flutter",
                    methodName = fileName,
                    params = "来源: $src",
                    result = "${bytes.size / 1024}KB"
                ),
                force = true
            )
        }
    }

    // ===== maps 工具 =====

    private data class Region(val start: Long, val end: Long, val path: String)

    /** 按 so 名找全部已加载区域（合并同一路径的相邻段由调用方决定，这里全返回） */
    private fun findRegions(soName: String): List<Region> {
        val out = ArrayList<Region>()
        try {
            java.io.BufferedReader(java.io.FileReader("/proc/self/maps")).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (!line.contains(soName)) continue
                    val sp = line.indexOf(' ')
                    val dash = line.indexOf('-')
                    if (sp <= 0 || dash <= 0 || dash > sp) continue
                    val perms = line.substring(sp + 1, sp + 5)
                    if (perms.length < 4 || perms[0] != 'r') continue
                    val path = line.substringAfterLast(' ').trim()
                    // P3-3 修复：endsWith("libapp.so") 会命中 "mylibapp.so"，
                    // 按 "/libapp.so" 路径段精确匹配
                    if (path.isEmpty() || !path.endsWith("/$soName")) continue
                    val start = line.substring(0, dash).toLong(16)
                    val end = line.substring(dash + 1, sp).toLong(16)
                    out.add(Region(start, end, path))
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /** 从 /proc/self/mem 按地址跨度读（分段读防单次失败；受体积上限约束） */
    private fun readRegion(start: Long, end: Long): ByteArray? {
        val len = (end - start).toInt()
        if (len <= 0 || len > MAX_DUMP_SO_BYTES) return null
        return try {
            RandomAccessFile("/proc/self/mem", "r").use { m ->
                m.seek(start)
                val out = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = m.read(out, got, minOf(1024 * 1024, len - got))
                    if (n <= 0) break
                    got += n
                }
                if (got == len) out else null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
