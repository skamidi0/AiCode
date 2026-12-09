package com.aicode.feature.vscreen.bridge

import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.FileObserver
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.io.File

/**
 * 特权常驻进程入口（由 Root/Shell 经 `su` 拉起）。
 *
 * 启动命令（App 侧 [BridgeHost] 生成）：
 * ```
 * CLASSPATH=<apk> exec /system/bin/app_process /system/bin --nice-name=<name>
 *     <mainClass> <package> <versionCode> <apkPath> <user>
 * ```
 *
 * 本进程没有 Application 初始化：只准备系统 Context、构造 [BridgeService]，把服务 Binder 通过 App
 * 的 [RootBridgeProvider] 回传给宿主；之后常驻 Looper。App 进程重启后会再次写请求文件，这里重新
 * 投递 Binder。收到 [BridgeService.DESTROY_CODE] 时释放显示并退出。
 *
 * 参数：args[0]=package，args[1]=versionCode，args[2]=apk path，args[3]=android user。
 */
class BridgeMain {

    companion object {
        const val DIR = "/data/local/tmp"
        const val PID = "$DIR/aicode-vscreen-root.pid"
        const val REQ = "$DIR/aicode-vscreen-root.req"
        const val NICE_NAME = "aicode-vscreen:root"
        const val METHOD = "binder"
        const val KEY_BINDER = "binder"
        const val KEY_UID = "uid"
        const val KEY_PROTOCOL = "protocol"

        @Volatile
        private var keep: Any? = null

        @JvmStatic
        fun main(args: Array<String>) {
            val pkg = args.getOrNull(0) ?: return fail("missing package")
            val version = args.getOrNull(1) ?: "0"
            val apk = args.getOrNull(2).orEmpty()
            val user = args.getOrNull(3)?.toIntOrNull() ?: 0

            runCatching { if (Looper.getMainLooper() == null) Looper.prepareMainLooper() }
            val ctx = runCatching { systemContext() }
                .onFailure { log("system context: ${it.message}") }
                .getOrNull()
            val service = BridgeService(ctx)

            runCatching {
                File(PID).writeText("${Process.myPid()} $version ${Process.myUid()}\n")
                File(PID).setReadable(true, false)
            }.onFailure { log("pid file: ${it.message}") }

            val send = { reason: String ->
                Thread({
                    val r = runCatching { deliver(pkg, user, service) }
                    log("binder to $pkg ($reason): " +
                        (r.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "ok"))
                }, "vscreen-root-send").apply { isDaemon = true }.start()
            }

            val watcher = object : FileObserver(File(DIR), CLOSE_WRITE or MOVED_TO) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == File(REQ).name) send("asked")
                }
            }
            watcher.startWatching()
            keep = watcher

            send("start")
            log("up: uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} pkg=$pkg v$version")
            Looper.loop()
        }

        private fun systemContext(): android.content.Context {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            return at.getMethod("getSystemContext").invoke(thread) as android.content.Context
        }

        private fun installed(pkg: String): Boolean = runCatching {
            val p = ProcessBuilder("cmd", "package", "path", pkg).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.contains("package:")
        }.getOrDefault(true)

        private fun fail(msg: String) {
            log(msg)
            System.exit(1)
        }

        private fun log(msg: String) = System.err.println("aicode-vscreen-root: $msg")

        /**
         * 把 [service] 交给 App：对其 RootLink Provider 发起一次调用（系统外部 Provider 访问，
         * shell / root 持有该能力）。调用签名在 Android 11 / 12 有差异，[callArgs] 覆盖两种重载。
         */
        internal fun deliver(pkg: String, user: Int, service: IBinder) {
            val am = activityManager()
            val authority = "$pkg.root"
            val token = Binder()
            val get = am.javaClass.methods.first { it.name == "getContentProviderExternal" }
            val holder = when (get.parameterTypes.size) {
                4 -> get.invoke(am, authority, user, token, "aicode-vscreen")
                else -> get.invoke(am, authority, user, token)
            } ?: error("provider $authority not found (app not installed for user $user?)")
            try {
                val provider = holder.javaClass.getField("provider").get(holder)
                    ?: error("provider $authority has no binder")
                val extras = Bundle().apply {
                    putBinder(KEY_BINDER, service)
                    putInt(KEY_UID, Process.myUid())
                    putInt(KEY_PROTOCOL, BridgeService.PROTOCOL)
                }
                val call = provider.javaClass.methods.filter { it.name == "call" }
                    .firstNotNullOfOrNull { m -> callArgs(m.parameterTypes, authority, extras)?.let { m to it } }
                    ?: error("no known IContentProvider.call signature")
                call.first.invoke(provider, *call.second)
            } finally {
                runCatching {
                    val rm = am.javaClass.methods.firstOrNull { it.name == "removeContentProviderExternalAsUser" }
                    if (rm != null) rm.invoke(am, authority, token, user)
                    else am.javaClass.methods.first { it.name == "removeContentProviderExternal" }.invoke(am, authority, token)
                }
            }
        }

        /** 匹配一个 IContentProvider.call 重载的实参；未知签名返回 null。 */
        internal fun callArgs(types: Array<Class<*>>, authority: String, extras: Bundle): Array<Any?>? {
            val uid = Process.myUid()
            val caller = if (uid == 0) "root" else "com.android.shell"
            val s = String::class.java
            val b = Bundle::class.java
            if (types.size >= 5 && types[0].name == "android.content.AttributionSource") {
                val bundleIdx = types.indexOfFirst { it == b }
                if (bundleIdx == 4 && types[1] == s && types[2] == s && types[3] == s) {
                    return Array<Any?>(types.size) { i ->
                        when (i) {
                            0 -> attribution(if (uid == 0) null else caller)
                            1 -> authority
                            2 -> METHOD
                            3 -> null
                            4 -> extras
                            else -> defaultArg(types[i])
                        }
                    }
                }
                if (bundleIdx == 5 && types[1] == s && types[2] == s && types[3] == s && types[4] == s) {
                    return Array<Any?>(types.size) { i ->
                        when (i) {
                            0 -> attribution(if (uid == 0) null else caller)
                            1 -> null
                            2 -> authority
                            3 -> METHOD
                            4 -> null
                            5 -> extras
                            else -> defaultArg(types[i])
                        }
                    }
                }
            }
            return when {
                types.size == 6 && types.take(5).all { it == s } && types[5] == b ->
                    arrayOf(caller, null, authority, METHOD, null, extras)
                types.size == 5 && types.take(4).all { it == s } && types[4] == b ->
                    arrayOf(caller, authority, METHOD, null, extras)
                else -> null
            }
        }

        private fun defaultArg(t: Class<*>): Any? = when (t) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            else -> null
        }

        private fun attribution(pkg: String?): Any {
            val b = Class.forName("android.content.AttributionSource\$Builder")
                .getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
            if (pkg != null) {
                b.javaClass.getMethod("setPackageName", String::class.java).invoke(b, pkg)
            }
            return b.javaClass.getMethod("build").invoke(b)!!
        }

        private fun activityManager(): Any {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "activity") as IBinder
            return Class.forName("android.app.IActivityManager\$Stub").getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)!!
        }

    }
}
