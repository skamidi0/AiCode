package com.aicode.feature.vscreen.bridge

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.aicode.core.util.FileLogger
import com.aicode.feature.root.domain.RootShell
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App 侧 Root 常驻桥代理。
 *
 * 职责：
 * - 经 `su` 拉起（或复用）特权 [BridgeMain] 进程；脚本按 pid 文件版本复用旧进程，否则替换；
 * - 通过 [RootBridgeProvider] 接收服务 Binder，死亡后解除关联；
 * - 封装 Binder 事务：CREATE / RELEASE / PING / INJECT_TAP / INJECT_SWIPE / INJECT_KEY / INJECT_TEXT；
 * - 释放后端时发送 [BridgeService.DESTROY_CODE]，让特权进程退出。
 *
 * 本类不创建 VirtualDisplay（那是特权进程的事），也不持有 ImageReader；显示会话句柄由后端管理。
 */
@Singleton
class BridgeHost @Inject constructor(
    @ApplicationContext private val context: Context
) {
    /** 启动（或复用）特权服务；Binder 到达前阻塞等待。安全重复调用：同一时刻只跑一次启动。 */
    fun ensureStarted(): Result<IBinder> = State.ensureStarted(context)

    /** Provider 回调：服务把 Binder 交回宿主。系统创建 Provider，不经 Hilt，因此挂在伴生对象。 */
    fun onBinder(b: IBinder, serviceUid: Int, protocol: Int) = State.onBinder(b, serviceUid, protocol)

    /** 当前存活 Binder；未启动或已死亡返回 null。 */
    fun activeBinder(): IBinder? = binder?.takeIf { it.isBinderAlive }

    /** 服务 uid（2000 shell 或 0 root）；未连接为 -1。 */
    fun serviceUidValue(): Int = serviceUid

    /** 发送 CREATE 事务，返回 displayId 与实际生效 flags；Surface 由调用方写入 Parcel。 */
    fun createDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        flags: Int,
        surface: android.view.Surface?
    ): CreateDisplayResult {
        val b = activeBinder() ?: return CreateDisplayResult.failure("特权桥服务未连接。")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(BridgeService.DESCRIPTOR)
            data.writeString(name)
            data.writeInt(width)
            data.writeInt(height)
            data.writeInt(dpi)
            data.writeInt(flags)
            surface?.writeToParcel(data, 0)
            val ok = runCatching { b.transact(BridgeService.CREATE, data, reply, 0) }.getOrDefault(false)
            if (!ok) return CreateDisplayResult.failure("CREATE 事务被桥进程拒绝。")
            reply.setDataPosition(0)
            val status = reply.readInt()
            if (status != 0) {
                CreateDisplayResult.failure(reply.readString() ?: "创建虚拟显示失败。")
            } else {
                val id = reply.readInt()
                val actualFlags = reply.readInt()
                val rejected = reply.readString().orEmpty()
                CreateDisplayResult(ok = true, displayId = id, flags = actualFlags, rejected = rejected, message = "")
            }
        } catch (t: Throwable) {
            FileLogger.e(TAG, "createDisplay transaction failed", t)
            CreateDisplayResult.failure(t.message ?: "创建虚拟显示异常。")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun releaseDisplay(displayId: Int) = transactOne(BridgeService.RELEASE) { data ->
        data.writeInt(displayId)
    }

    fun ping(): Boolean {
        val b = activeBinder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(BridgeService.DESCRIPTOR)
            runCatching { b.transact(BridgeService.PING, data, reply, 0) }.getOrDefault(false)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun tap(displayId: Int, x: Int, y: Int): Boolean =
        transactInject(BridgeService.INJECT_TAP) { data ->
            data.writeInt(displayId); data.writeInt(x); data.writeInt(y)
        }

    fun swipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        transactInject(BridgeService.INJECT_SWIPE) { data ->
            data.writeInt(displayId); data.writeInt(x1); data.writeInt(y1)
            data.writeInt(x2); data.writeInt(y2); data.writeInt(durationMs)
        }

    fun key(displayId: Int, keyCode: Int, longPress: Boolean): Boolean =
        transactInject(BridgeService.INJECT_KEY) { data ->
            data.writeInt(displayId); data.writeInt(keyCode); data.writeInt(if (longPress) 1 else 0)
        }

    fun text(displayId: Int, text: String): Boolean =
        transactInject(BridgeService.INJECT_TEXT) { data ->
            data.writeInt(displayId); data.writeString(text)
        }

    /** 通知特权进程退出；DeadObject 属预期（进程随即结束）。 */
    fun destroy() {
        val b = binder ?: return
        binder = null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        runCatching { b.transact(BridgeService.DESTROY_CODE, data, reply, 0) }
        data.recycle()
        reply.recycle()
    }

    private inline fun transactInject(code: Int, write: (Parcel) -> Unit): Boolean {
        val b = activeBinder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(BridgeService.DESCRIPTOR)
            write(data)
            val ok = runCatching { b.transact(code, data, reply, 0) }.getOrDefault(false)
            if (!ok) return false
            reply.setDataPosition(0)
            reply.readInt() == 0 && reply.readInt() == 1
        } catch (t: Throwable) {
            FileLogger.w(TAG, "inject tx=$code failed: ${t.message}")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private inline fun transactOne(code: Int, write: (Parcel) -> Unit) {
        val b = activeBinder() ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(BridgeService.DESCRIPTOR)
            write(data)
            runCatching { b.transact(code, data, reply, 0) }
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * `su` 执行的启动脚本：复用本版本已运行的服务进程，否则停掉旧进程后以 shell（uid 2000，
     * 支持时）或 root 身份重新拉起；进程脱离 App 进程组，App 被杀后服务继续存活。
     */
    private fun buildScript(pkg: String, version: Int, apk: String, user: Int): String {
        val pidBase = BridgeMain.PID.removeSuffix(".pid")
        val name = BridgeMain.NICE_NAME
        val main = BridgeMain::class.java.name
        return """
            P=$pidBase
            V=$version
            A='$apk'
            if [ -f ${'$'}P.pid ]; then
              read OP OV OU < ${'$'}P.pid
              if [ -n "${'$'}OP" ] && grep -q "$name" /proc/${'$'}OP/cmdline 2>/dev/null; then
                if [ "${'$'}OV" = "${'$'}V" ]; then echo x > ${'$'}P.req; echo "$REUSED_MARKER ${'$'}OP ${'$'}OU"; exit 0; fi
                kill ${'$'}OP 2>/dev/null; sleep 0.3
              fi
            fi
            rm -f ${'$'}P.pid ${'$'}P.req
            C="CLASSPATH=${'$'}A exec /system/bin/app_process /system/bin --nice-name=$name $main $pkg ${'$'}V ${'$'}A $user"
            if [ "${'$'}(su 2000 -c 'id -u' </dev/null 2>/dev/null)" = 2000 ]; then
              nohup su 2000 -c "${'$'}C" </dev/null >${'$'}P.log 2>&1 &
            else
              nohup sh -c "${'$'}C" </dev/null >${'$'}P.log 2>&1 &
            fi
            i=0
            while [ ${'$'}i -lt 50 ] && [ ! -s ${'$'}P.pid ]; do sleep 0.2; i=${'$'}((i+1)); done
            if [ -s ${'$'}P.pid ]; then
              read NP NV NU < ${'$'}P.pid
              for g in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs; do [ -w ${'$'}g ] && echo ${'$'}NP > ${'$'}g 2>/dev/null; done
              echo "$STARTED_MARKER ${'$'}NP ${'$'}NU"
            else
              echo "$FAILED_MARKER"; tail -n 20 ${'$'}P.log 2>/dev/null
            fi
            exit 0
        """.trimIndent() + "\n"
    }

    data class CreateDisplayResult(
        val ok: Boolean,
        val displayId: Int,
        val flags: Int,
        val rejected: String,
        val message: String
    ) {
        companion object {
            fun failure(message: String) = CreateDisplayResult(
                ok = false, displayId = -1, flags = 0, rejected = "", message = message
            )
        }
    }

    companion object State {
        @Volatile
        var binder: IBinder? = null
            private set
        @Volatile
        var serviceUid: Int = -1
            private set
        @Volatile
        private var lastError: String? = null
        private val latch = CountDownLatch(1)
        private val starting = AtomicBoolean(false)

        fun onBinder(b: IBinder, incomingUid: Int, protocol: Int) {
            if (protocol != BridgeService.PROTOCOL) {
                FileLogger.w(TAG, "binder protocol $protocol (want ${BridgeService.PROTOCOL}): ignored")
                return
            }
            if (!b.isBinderAlive) return
            runCatching {
                b.linkToDeath({
                    if (binder === b) {
                        binder = null
                        FileLogger.w(TAG, "root bridge service died")
                    }
                }, 0)
            }
            binder = b
            serviceUid = incomingUid
            FileLogger.i(TAG, "root bridge connected (uid $incomingUid)")
            latch.countDown()
        }

        fun ensureStarted(appContext: Context): Result<IBinder> {
            binder?.takeIf { it.isBinderAlive }?.let { return Result.success(it) }
            if (!starting.compareAndSet(false, true)) {
                return awaitBinder()
            }
            return try {
                val app = appContext.applicationContext
                val apk = app.applicationInfo.sourceDir.orEmpty()
                val user = Process.myUid() / 100_000
                val version = runCatching {
                    val info = app.packageManager.getPackageInfo(app.packageName, 0)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                        info.longVersionCode.toInt()
                    } else {
                        info.versionCode
                    }
                }.getOrDefault(0)
                val script = buildScript(app.packageName, version, apk, user)
                val result = runBlocking(Dispatchers.IO) {
                    RootShell.run(script, SU_TIMEOUT_MS)
                }
                val text = result.output.trim()
                FileLogger.i(TAG, "su bridge launch exit=${result.exitCode}: ${text.take(400)}")
                if (!text.contains(STARTED_MARKER) && !text.contains(REUSED_MARKER)) {
                    lastError = "特权桥进程启动失败：${text.lines().lastOrNull { it.isNotBlank() }?.take(160).orEmpty()}"
                    return Result.failure(IllegalStateException(lastError))
                }
                val outcome = awaitBinder()
                starting.set(false)
                outcome
            } catch (t: Throwable) {
                starting.set(false)
                FileLogger.e(TAG, "bridge start failed", t)
                lastError = t.message
                Result.failure(t)
            }
        }

        private fun awaitBinder(): Result<IBinder> {
            binder?.takeIf { it.isBinderAlive }?.let { return Result.success(it) }
            latch.await(BINDER_WAIT_S, TimeUnit.SECONDS)
            return binder?.takeIf { it.isBinderAlive }?.let { Result.success(it) }
                ?: Result.failure(IllegalStateException(lastError ?: "特权桥进程已启动但 Binder 未到达"))
        }

        private fun buildScript(pkg: String, version: Int, apk: String, user: Int): String {
            val pidBase = BridgeMain.PID.removeSuffix(".pid")
            val name = BridgeMain.NICE_NAME
            val main = BridgeMain::class.java.name
            return """
                P=$pidBase
                V=$version
                A='$apk'
                if [ -f ${'$'}P.pid ]; then
                  read OP OV OU < ${'$'}P.pid
                  if [ -n "${'$'}OP" ] && grep -q "$name" /proc/${'$'}OP/cmdline 2>/dev/null; then
                    if [ "${'$'}OV" = "${'$'}V" ]; then echo x > ${'$'}P.req; echo "$REUSED_MARKER ${'$'}OP ${'$'}OU"; exit 0; fi
                    kill ${'$'}OP 2>/dev/null; sleep 0.3
                  fi
                fi
                rm -f ${'$'}P.pid ${'$'}P.req
                C="CLASSPATH=${'$'}A exec /system/bin/app_process /system/bin --nice-name=$name $main $pkg ${'$'}V ${'$'}A $user"
                if [ "${'$'}(su 2000 -c 'id -u' </dev/null 2>/dev/null)" = 2000 ]; then
                  nohup su 2000 -c "${'$'}C" </dev/null >${'$'}P.log 2>&1 &
                else
                  nohup sh -c "${'$'}C" </dev/null >${'$'}P.log 2>&1 &
                fi
                i=0
                while [ ${'$'}i -lt 50 ] && [ ! -s ${'$'}P.pid ]; do sleep 0.2; i=${'$'}((i+1)); done
                if [ -s ${'$'}P.pid ]; then
                  read NP NV NU < ${'$'}P.pid
                  for g in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs; do [ -w ${'$'}g ] && echo ${'$'}NP > ${'$'}g 2>/dev/null; done
                  echo "$STARTED_MARKER ${'$'}NP ${'$'}NU"
                else
                  echo "$FAILED_MARKER"; tail -n 20 ${'$'}P.log 2>/dev/null
                fi
                exit 0
            """.trimIndent() + "\n"
        }

        private const val TAG = "VScreenBridgeHost"
        private const val SU_TIMEOUT_MS = 40_000L
        private const val BINDER_WAIT_S = 10L
        private const val STARTED_MARKER = "AVS started"
        private const val REUSED_MARKER = "AVS reused"
        private const val FAILED_MARKER = "AVS failed"
    }
}
