package com.aicode.core.util

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主线程卡顿采集：后台线程定期向主线程投递一个标记任务；如果标记任务超过阈值仍未执行，
 * 说明主线程 Looper 被阻塞，此时把主线程当前堆栈写入 [FileLogger]，供 ANR 后定位阻塞点。
 *
 * 采集本身运行在 IO 调度器上，不做磁盘解析或业务计算；只在卡顿达到阈值时落盘一次堆栈。
 */
object MainThreadLagMonitor {
    private const val TAG = "MainThreadLag"
    private const val CHECK_INTERVAL_MS = 1_000L
    private const val LAG_THRESHOLD_MS = 1_000L
    private const val MAX_DUMPS = 10
    private const val STACK_LIMIT = 120

    private val mainThread: Thread = Looper.getMainLooper().thread
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var started = false
    private var dumpCount = 0

    fun start(scope: CoroutineScope) {
        if (started) return
        started = true
        FileLogger.i(TAG, "主线程卡顿采集已启动，阈值 ${LAG_THRESHOLD_MS}ms，最多记录 $MAX_DUMPS 次")
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val marker = AtomicBoolean(false)
                val postedAt = SystemClock.elapsedRealtime()
                mainHandler.post { marker.set(true) }
                delay(CHECK_INTERVAL_MS)

                if (!marker.get()) {
                    val blockedMs = SystemClock.elapsedRealtime() - postedAt
                    if (blockedMs >= LAG_THRESHOLD_MS && dumpCount < MAX_DUMPS) {
                        dumpCount++
                        val stack = mainThread.stackTrace
                            .take(STACK_LIMIT)
                            .joinToString(separator = "\n", prefix = "主线程堆栈:\n") { element ->
                                "    at $element"
                            }
                        FileLogger.w(
                            TAG,
                            "主线程疑似卡顿 ${blockedMs}ms，线程=${mainThread.name}，状态=${mainThread.state}" +
                                "（第 $dumpCount/$MAX_DUMPS 次）\n$stack"
                        )
                    }
                }
            }
        }
    }
}
