package com.aicode.feature.loghunter.hook

import android.content.Context
import android.os.Process
import android.util.Log
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.GlobalConfig
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.OutputConfig
import com.aicode.feature.loghunter.common.Profile
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 日志管道：限流 → 采样 → 去重 → 缓冲 → 多路输出（文件 / Logcat / 下载目录 / 主程序桥接 / 悬浮面板）。 */
object LogEngine {

    private const val QUEUE_CAP = 10000
    private const val NOTIFY_INTERVAL = 250L

    private val queue = LinkedBlockingQueue<LogRecord>(QUEUE_CAP)
    private val bufferLock = Any()
    private val buffer = ArrayDeque<LogRecord>()
    private val listeners = LinkedHashSet<(List<LogRecord>) -> Unit>()
    private val running = AtomicBoolean(false)

    // ===== 暂停三态模型（P2-7 修复）=====
    // 旧实现只有一个 paused 字段：Bridge.start 时按 captureMode 设一次，
    // 「刷新配置」/watchConfig 都不重估 → 用户把主动捕获改回实时捕获后
    // paused 仍是 true，日志停记录但 UI 显示「记录中」。
    // 现拆成三个来源：
    //   autoPaused   —— 由 captureMode（主动捕获默认暂停）+ onlyRecordWhenOpen 派生；
    //   userPaused   —— 用户通过面板/「停止」命令手动暂停；
    //   autoSuppressed —— 用户在主动捕获里按了「开始」，压制本轮自动暂停。
    // 配置变更时统一走 reevaluatePaused() 重算 auto 部分，用户手动状态不被冲掉。
    @Volatile
    private var autoPaused: Boolean = false

    @Volatile
    private var userPaused: Boolean = false

    @Volatile
    private var autoSuppressed: Boolean = false

    val paused: Boolean
        get() = (autoPaused && !autoSuppressed) || userPaused

    /** 用户手动「开始记录」：清手动暂停并压制本轮自动暂停 */
    fun resumeRecording() {
        userPaused = false
        autoSuppressed = true
    }

    /** 用户手动「停止记录」 */
    fun pauseRecording() {
        userPaused = true
    }

    /** 面板暂停/继续切换 */
    fun togglePaused(): Boolean {
        if (paused) resumeRecording() else pauseRecording()
        return paused
    }

    // ===== B-1 修复：计数器改用原子类型，多 Hook 线程并发 ++ 不再丢数据 =====
    private val totalCounter = AtomicLong(0)
    private val droppedCounter = AtomicLong(0)
    private val dedupedCounter = AtomicLong(0)
    private val rateDroppedCounter = AtomicLong(0)

    @Volatile
    var fileSink: FileSink? = null

    /** 3.0：so 通道独立 FileSink（soLog 开启时才创建） */
    @Volatile
    var soFileSink: FileSink? = null

    @Volatile
    var mirrorSink: MirrorSink? = null

    /** 3.0：so 通道独立 MirrorSink */
    @Volatile
    var soMirrorSink: MirrorSink? = null

    @Volatile
    var bridgeSink: BridgeSink? = null

    @Volatile
    var cfg: GlobalConfig = GlobalConfig.default()

    @Volatile
    var profile: Profile = Profile()

    @Volatile
    var format: String = Const.DEFAULT_FORMAT

    private var writer: Thread? = null

    /** P2-2 修复：submit 可能在多个 Hook 线程并发调用，lastKeyLine 需保证可见性 */
    @Volatile
    private var lastKeyLine: String = ""
    private val windowLock = Any()
    private var windowStart = 0L
    private var windowCount = 0
    private var lastNotify = 0L
    private var context: Context? = null

    /**
     * 启动（或热更新重启）日志管道。
     * B-3 修复：旧实现 running.getAndSet(true) 使二次调用直接 return，
     * 导致配置热更新（换路径模板 / 开关 sink）后 sink 不重建、旧线程继续写旧配置。
     * 现改为：若已在运行，先安全停掉旧管道再以新配置重建。
     */
    fun start(ctx: Context, config: GlobalConfig, prof: Profile) {
        if (running.getAndSet(true)) {
            // 已在运行 → 热更新：停旧管道（保留队列中的存量数据），再按新配置重建
            teardown()
        }
        context = ctx
        cfg = config
        profile = prof
        CallTracer.sync(prof)
        Redact.sync(prof)
        Condition.sync(prof)
        SoExcl.sync(prof)
        format = config.output.format
        val out: OutputConfig = config.output
        if (out.writeFile) {
            fileSink = FileSink(ctx, out, config.let { HookEnv.effPkg() }, HookEnv.processName, Const.CHANNEL_DEX)
            // 3.0：so 通道独立文件，仅在手动开启 soLog 时创建
            if (prof.soLog) {
                soFileSink = FileSink(ctx, out, HookEnv.effPkg(), HookEnv.processName, Const.CHANNEL_SO)
            }
        }
        if (out.mirrorDownloads) {
            mirrorSink = MirrorSink(ctx, out, HookEnv.effPkg(), Const.CHANNEL_DEX)
            if (prof.soLog) {
                soMirrorSink = MirrorSink(ctx, out, HookEnv.effPkg(), Const.CHANNEL_SO)
            }
        }
        if (out.bridgeApp) bridgeSink = BridgeSink(ctx, out, HookEnv.effPkg(), config.token)

        writer = Thread({
            val batch = ArrayList<LogRecord>(64)
            while (running.get()) {
                try {
                    val first = queue.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (first != null) {
                        batch.clear()
                        batch.add(first)
                        queue.drainTo(batch, 200)
                        dispatch(batch)
                    } else {
                        fileSink?.rotateIfNeeded()
                        soFileSink?.rotateIfNeeded()
                        mirrorSink?.flush()
                        soMirrorSink?.flush()
                        bridgeSink?.flush()
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    Log.w(Const.APP_NAME, "写出线程异常: $t")
                }
            }
        }, "${Const.APP_NAME}-写出").apply { isDaemon = true }
        writer?.start()
    }

    /** 停掉旧管道（start 热更新时调用；保留 queue 存量由新线程继续消费） */
    private fun teardown() {
        running.set(false)
        writer?.interrupt()
        writer = null
        fileSink?.close(); fileSink = null
        soFileSink?.close(); soFileSink = null
        mirrorSink?.close(); mirrorSink = null
        soMirrorSink?.close(); soMirrorSink = null
        bridgeSink?.close(); bridgeSink = null
    }

    fun stop() {
        running.set(false)
        writer?.interrupt()
        flushNow()
        fileSink?.close(); fileSink = null
        soFileSink?.close(); soFileSink = null
        mirrorSink?.close(); mirrorSink = null
        soMirrorSink?.close(); soMirrorSink = null
        bridgeSink?.close(); bridgeSink = null
    }

    fun flushNow() {
        val batch = ArrayList<LogRecord>(256)
        queue.drainTo(batch, 512)
        if (batch.isNotEmpty()) dispatch(batch)
        mirrorSink?.flush()
        soMirrorSink?.flush()
        bridgeSink?.flush()
    }

    /** 提交一条日志（在 Hook 回调中调用，必须极快） */
    fun submit(rec: LogRecord, force: Boolean = false) {
        if (!running.get()) return
        if (paused && !force) return
        // F4 条件记录：在脱敏之前求值（用户的条件值基于原始数据，脱敏后的占位符
        // 不该参与匹配）。放在采样/限流/去重最前面，不命中的记录尽早丢弃。
        // force 事件（崩溃 / 规则包业务事件）不受条件约束，与采样/限流/去重一致。
        if (!force && !Condition.hit(rec)) {
            Condition.noteDropped()
            return
        }
        // 自动脱敏（默认关；开启时在所有出口写入前统一替换敏感数据）
        if (Redact.enabled) Redact.apply(rec)
        val p = profile

        // 采样
        // 语义：sampleRate = N 表示「每 N 条留 1 条」（不是百分比）。
        // P2-1：旧实现注释缺失导致设置页文案被理解成百分比，现统一为「每 N 条留 1 条」，
        // 并在设置页文案中明确说明，避免用户设了值却对不上号。
        // P1-4 修复：force 事件（崩溃 / 规则包业务事件 / 注入版启动信息）必须必达，
        // 采样与去重同样不能吞掉它们——此前只绕过了 paused 与限流。
        if (!force && p.sampleRate > 1 && (totalCounter.get() % p.sampleRate) != 0L) return
        // 限流（B-4 修复：force 事件绕过期流窗口，保证脱壳/崩溃等关键记录必达；
        // 计数器与窗口判断加锁，避免多线程把窗口拧松）
        val now = System.currentTimeMillis()
        if (!force) {
            synchronized(windowLock) {
                if (now - windowStart >= 1000) {
                    windowStart = now
                    windowCount = 0
                }
                if (p.ratePerSec in 1..999999 && windowCount >= p.ratePerSec) {
                    rateDroppedCounter.incrementAndGet()
                    return
                }
                windowCount++
            }
        }

        // 去重（连续相同条目合并计数）
        // P1-4 修复：force 事件不参与去重——崩溃/业务事件被合并计数会让用户
        // 误以为「没有重复调用」，且关键记录可能整条消失。
        if (p.dedupe && !force) {
            val line = "${rec.className}#${rec.methodName}|${rec.params}|${rec.result}"
            if (line == lastKeyLine) {
                dedupedCounter.incrementAndGet()
                return
            }
            lastKeyLine = line
        }

        if (rec.pkg.isEmpty()) rec.pkg = HookEnv.effPkg()
        if (rec.process.isEmpty()) rec.process = HookEnv.processName
        if (rec.pid == 0) rec.pid = Process.myPid()
        if (rec.tid == 0) {
            try {
                rec.tid = android.os.Process.myTid()
            } catch (_: Throwable) {
            }
        }
        // P1-12 修复：recordThread 开关此前只有定义没有消费，线程名恒被记录。
        // 现按开关决定是否采集（关闭时 thread 留空，面板/文件里的线程列为空白）。
        if (rec.thread.isEmpty() && p.recordThread) rec.thread = Thread.currentThread().name
        if (rec.channel.isEmpty()) rec.channel = Const.CHANNEL_DEX

        totalCounter.incrementAndGet()

        synchronized(bufferLock) {
            buffer.addLast(rec)
            val max = cfg.output.bufferSize.coerceAtLeast(200)
            while (buffer.size > max) buffer.removeFirst()
        }

        if (!queue.offer(rec)) droppedCounter.incrementAndGet()
    }

    private fun dispatch(batch: List<LogRecord>) {
        val out = cfg.output
        // 3.0：按通道拆分成两批，dex / so 各自写各自的文件与镜像目录
        val dexBatch = batch.filter { it.channel != Const.CHANNEL_SO }
        val soBatch = batch.filter { it.channel == Const.CHANNEL_SO }
        val fmt = pickFormat(out)
        if (out.writeFile || out.mirrorDownloads) {
            if (dexBatch.isNotEmpty()) {
                val sb = StringBuilder()
                dexBatch.forEach { sb.append(it.format(fmt)) }
                val text = sb.toString()
                if (out.writeFile) fileSink?.write(text)
                mirrorSink?.write(text)
            }
            if (soBatch.isNotEmpty()) {
                val sb = StringBuilder()
                soBatch.forEach { sb.append(it.format(fmt)) }
                val text = sb.toString()
                if (out.writeFile) soFileSink?.write(text) ?: run {
                    // soLog 被中途关掉时，so 记录仍进 dex 文件兜底，避免数据凭空丢失
                    if (out.writeFile) fileSink?.write(text)
                }
                soMirrorSink?.write(text) ?: run {
                    if (out.mirrorDownloads) mirrorSink?.write(text)
                }
            }
        }
        if (out.logcat) {
            for (r in batch) {
                when (r.level) {
                    "V" -> Log.v(r.tagName(), r.oneLine())
                    "D" -> Log.d(r.tagName(), r.oneLine())
                    "I" -> Log.i(r.tagName(), r.oneLine())
                    "W" -> Log.w(r.tagName(), r.oneLine())
                    "E" -> Log.e(r.tagName(), r.oneLine())
                    else -> Log.d(r.tagName(), r.oneLine())
                }
            }
        }
        bridgeSink?.push(batch)

        val now = System.currentTimeMillis()
        if (now - lastNotify >= NOTIFY_INTERVAL && listeners.isNotEmpty()) {
            lastNotify = now
            val copy = ArrayList(batch)
            // P2-1 修复：addListener/removeListener 有锁而遍历没有，
            // 面板显示/隐藏（主线程）与写出线程并发增删会抛 ConcurrentModificationException，
            // 导致整批最多 512 条日志丢失。改为持锁取快照后遍历快照。
            val snapshot = synchronized(listeners) { listeners.toList() }
            HookEnv.runOnMain {
                snapshot.forEach { cb ->
                    try {
                        cb(copy)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    /**
     * P2-7 修复：captureMode 在「实时 ↔ 主动」之间热切换后，旧实现不会重估 paused，
     * 用户改回实时捕获后日志仍停记录但 UI 显示「记录中」。
     * 配置应用后统一调用本方法重新计算自动暂停部分（用户手动暂停/开始的状态保留）。
     */
    fun reevaluatePaused() {
        autoPaused = cfg.float.onlyRecordWhenOpen || profile.captureMode == Const.CAPTURE_ACTIVE
        autoSuppressed = false
    }

    /**
     * 选取输出格式模板。
     * 历史缺陷（2.2.0 P0-2）：旧实现直接 return Const.DEFAULT_FORMAT，忽略用户在
     * 设置页配置的 OutputConfig.format，导致「日志格式模板」设置完全不生效。
     * 现按 output.format 输出，为空或非法时回退默认模板；
     * 仅允许已知占位符，防止用户模板注入换行/非法字符破坏 jsonl 单行结构。
     *
     * P3-2：旧实现的 FORMAT_TOKEN.replace 是恒等替换（死代码），且占位符清单缺
     * PACKAGE/DATETIME/KIND/LOCATION（与 LogRecord.tokens 不一致，用户配了也不替换）。
     * 现在改为真正的逐字符扫描过滤：
     * · 已知占位符原样保留；未知 [XXX] 整体移除（避免 typo 字面量写进每条日志）；
     * · \n 保留（模板允许换行）；\r 等其余控制字符替换为空格，防止破坏行结构。
     */
    private fun pickFormat(out: OutputConfig): String {
        val tpl = out.format.trim()
        if (tpl.isEmpty()) return Const.DEFAULT_FORMAT
        val sb = StringBuilder(tpl.length)
        var i = 0
        while (i < tpl.length) {
            val c = tpl[i]
            if (c == '[') {
                val end = tpl.indexOf(']', i + 1)
                if (end in i + 2 until tpl.length) {
                    val name = tpl.substring(i + 1, end)
                    if (name in KNOWN_TOKENS) sb.append(tpl, i, end + 1)
                    i = end + 1
                    continue
                }
            }
            sb.append(if (c == '\n' || !c.isISOControl()) c else ' ')
            i++
        }
        val cleaned = sb.toString()
        return if (cleaned.any { !it.isWhitespace() }) cleaned else Const.DEFAULT_FORMAT
    }

    /** 允许出现在格式模板里的占位符（与 LogRecord.tokens() 的键一致，另兼容历史 TAG） */
    private val KNOWN_TOKENS = setOf(
        "TIME", "DATETIME", "DATE", "LEVEL", "PACKAGE", "PROCESS", "PID", "TID",
        "THREAD", "CLASS", "METHOD", "SIGNATURE", "PARAMS", "RESULT", "THROW",
        "STACK", "COST", "KIND", "CHANNEL", "LOCATION", "TAG"
    )

    private fun LogRecord.tagName(): String = if (profile.tagPrefix.isNotEmpty()) profile.tagPrefix else Const.APP_NAME

    // ===== 缓冲与监听 =====

    val total: Long get() = totalCounter.get()
    val dropped: Long get() = droppedCounter.get()
    val deduped: Long get() = dedupedCounter.get()
    val rateDropped: Long get() = rateDroppedCounter.get()

    /** F4：被条件记录规则丢弃的条数 */
    val condDropped: Long get() = Condition.dropped

    fun snapshot(): List<LogRecord> = synchronized(bufferLock) { ArrayList(buffer) }

    fun recent(limit: Int): List<LogRecord> = synchronized(bufferLock) {
        val size = buffer.size
        val from = (size - limit).coerceAtLeast(0)
        val out = ArrayList<LogRecord>(size - from)
        var i = 0
        for (r in buffer) {
            if (i++ >= from) out.add(r)
        }
        out
    }

    fun addListener(cb: (List<LogRecord>) -> Unit) = synchronized(listeners) { listeners.add(cb) }

    fun removeListener(cb: (List<LogRecord>) -> Unit) = synchronized(listeners) { listeners.remove(cb) }

    fun clear() {
        synchronized(bufferLock) { buffer.clear() }
        queue.clear()
        lastKeyLine = ""
    }

    fun filePath(): String = fileSink?.currentPath() ?: soFileSink?.currentPath() ?: ""

    /** 3.0：so 通道当前文件路径（悬浮窗/通知展示用） */
    fun soFilePath(): String = soFileSink?.currentPath() ?: ""

    fun fileBytes(): Long = (fileSink?.currentSize() ?: 0L) + (soFileSink?.currentSize() ?: 0L)

    fun fileList(): List<String> = fileSink?.files() ?: emptyList()

    /** 3.0：so 通道文件列表 */
    fun soFileList(): List<String> = soFileSink?.files() ?: emptyList()

    fun stats(): String {
        val cond = condDropped
        return "共 $total 条 / 丢弃 $dropped / 合并 $deduped / 限流 $rateDropped" +
                if (cond > 0) " / 条件过滤 $cond" else ""
    }
}
