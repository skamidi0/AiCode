package com.aicode.feature.loghunter.hook

import android.util.Log
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.Profile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * 运行时插入 / 动态脱壳总控（3.0 高级功能）。
 *
 * 对加固应用：dex 在磁盘上是加密壳，只有运行后才会在内存里露出真实内容。
 * 本类按用户在设置里勾选的方案组合（见 [Const.UNPACK_METHODS]）从四个角度抓 dex：
 *
 * · M1 内存扫描（[MemScan]）——GG 修改器同款原理，全内存搜 DEX 魔数后整体 dump；
 * · M2 ClassLoader 拦截——hook BaseDexClassLoader 构造，拿到 dexPath 直接复制
 *   （对「从 APK 里动态加载 dex」的壳立竿见影）；
 * · M3 DexFile 拦截——hook DexFile 构造/openDexFile，拿 File 对象直接复制
 *   （隐藏 API，框架 Hook 不受限制）；
 * · M4 mCookie 派——hook DexFile 构造后反射读 mCookie 指针，按 art::DexFile
 *   布局取 begin_/size_ 从内存还原 dex（版本差异用「魔数校验」兜底）。
 *
 * 所有产出统一落「脱壳产出」目录，并镜像一份到下载目录（无 Root 也能取走）。
 * 每次 dump 都会往标准日志管道报一条（kind=UNPACK），与 dex/so 日志并列展示。
 */
object ShellHunter {

    @Volatile
    var installed: Boolean = false
        private set

    @Volatile
    var dumpedCount: Int = 0
        private set

    @Volatile
    var lastError: String? = null

    /** 已处理的 dexPath（M2/M3 去重）；回调（主线程）与 IO 线程都会碰，必须线程安全 */
    private val seenPaths = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * 脱壳 IO 队列：把「读 dex / 解 zip / 还原内存 dex」全部挪到这条后台线程上。
     * M2/M3/M4 的钩子回调跑在类加载线程上——应用启动期那常常就是主线程，
     * 在回调里 readBytes 一个大 APK 直接把应用卡成白屏（用户实测反馈）。
     */
    private val ioWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "日志猎手-脱壳IO").apply {
            priority = Thread.NORM_PRIORITY - 1
            isDaemon = true
        }
    }

    /** M1 扫描轮次计数 */
    private var scanRounds = 0

    /** M1 最多连续做多少轮（防长期占用） */
    private const val MAX_SCAN_ROUNDS = 12

    fun install(env: TargetEnv, p: Profile) {
        if (installed) return
        installed = true
        val methods = p.unpackMethods
        HookEnv.diag("运行时插入：启用方案 ${methods.joinToString("、").ifEmpty { "无" }}")

        if (Const.UNPACK_CLASSLOADER in methods) installM2(env)
        if (Const.UNPACK_DEXFILE in methods || Const.UNPACK_COOKIE in methods) installM3(env, p)
        if (Const.UNPACK_MEMSCAN in methods) scheduleM1()
    }

    // ===== 产出目录 =====

    private fun unpackDir(): File {
        val ctx = HookEnv.context
        val base = ctx?.getExternalFilesDir(null) ?: ctx?.filesDir ?: File("/sdcard")
        return File(base, "${Const.APP_NAME}/${HookEnv.effPkg()}/file/${Const.DIR_UNPACK}").apply { mkdirs() }
    }

    private fun stamp(): String =
        java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.CHINA).format(java.util.Date())

    /** 保存 dex 字节：应用私有目录 + 下载目录镜像，返回文件名 */
    private fun save(tag: String, data: ByteArray, src: String): String {
        val dir = unpackDir()
        val name = "${stamp()}-$tag-${src.substringAfterLast('/').replace('.', '_')}.dex"
        val f = File(dir, name)
        return try {
            FileOutputStream(f).use { it.write(data) }
            // 镜像到下载目录（无 Root 也能取走）
            val ctx = HookEnv.context
            if (ctx != null) {
                MediaStoreIo.createBinary(
                    ctx,
                    "${Const.MIRROR_ROOT}/${HookEnv.effPkg()}/file/${Const.DIR_UNPACK}",
                    name, data
                )
            }
            dumpedCount++
            LogEngine.submit(
                LogRecord(
                    level = "I", kind = "UNPACK",
                    className = "unpack://$tag",
                    methodName = name,
                    params = "来源: $src",
                    result = "${data.size / 1024}KB"
                ),
                force = true
            )
            name
        } catch (t: Throwable) {
            lastError = t.toString()
            ""
        }
    }

    // ===== M1 内存扫描 =====

    private fun scheduleM1() {
        val t = Thread({
            // 等应用启动稳定后再开扫，避开启动高峰
            try {
                Thread.sleep(20_000)
            } catch (_: Throwable) {
            }
            while (scanRounds < MAX_SCAN_ROUNDS) {
                try {
                    val p = HookEnv.profile
                    if (!p.unpackEnabled) break
                    scanRounds++
                    val minKb = p.unpackMinSize.coerceAtLeast(1)
                    val hits = MemScan.scanOnce(unpackDir(), "M1", minKb * 1024L)
                    hits.forEach { MemScan.reportHit(HookEnv.effPkg(), "M1", it) }
                    HookEnv.diag("运行时插入 M1：第 $scanRounds 轮扫描，新 dump ${hits.size} 个 dex")
                    // 每轮之间歇 60 秒，给设备喘息
                    Thread.sleep(60_000)
                } catch (_: Throwable) {
                    break
                }
            }
        }, "日志猎手-脱壳M1").apply { isDaemon = true }
        t.start()
    }

    // ===== M2 ClassLoader 拦截 =====

    private fun installM2(env: TargetEnv) {
        val ok = Hookers.hookByName(
            "dalvik.system.BaseDexClassLoader", env.classLoader,
            object : HookCallback() {
                override fun before(param: HookParam) {
                    val dexPath = param.args?.getOrNull(0) as? String ?: return
                    if (dexPath.isBlank()) return
                    val key = "M2|$dexPath"
                    if (!seenPaths.add(key)) return
                    // 只在本线程取参数，重活全部丢后台（本回调可能在主线程上）
                    ioWorker.execute { capturePath(key, dexPath, "M2") }
                }
            },
            "<init>", String::class.java, java.io.File::class.java, String::class.java, ClassLoader::class.java
        )
        HookEnv.diag(if (ok) "运行时插入 M2：类加载拦截已挂载" else "运行时插入 M2：挂载失败")
    }

    /** 从 dexPath（APK/ZIP/JAR/DEX 文件）里抽出 dex 字节并保存（在 IO 线程上跑） */
    private fun capturePath(key: String, path: String, tag: String) {
        if (path.isBlank()) return
        val f = File(path)
        try {
            when {
                // P2-10：readBytes 整读改为流式落盘——classes.dex 动辄 10~60MB，
                // IO 线程上反复做大对象分配是内存吃紧时卡顿/OOM 的来源之一
                path.endsWith(".dex") && f.canRead() -> {
                    FileInputStream(f).use { saveStream(tag, it, path) }
                }
                path.endsWith(".apk") || path.endsWith(".zip") || path.endsWith(".jar") -> {
                    ZipFile(f).use { zf ->
                        var i = 0
                        while (true) {
                            val en = zf.getEntry("classes${if (i == 0) "" else i + 1}.dex") ?: break
                            zf.getInputStream(en).use { saveStream(tag, it, "$path#${en.name}") }
                            i++
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            lastError = t.toString()
        }
    }

    /**
     * 从输入流**流式**落盘（1MB 分块边读边写），小于 [Const.UNPACK_MIN_DEX] 的
     * 直接删掉半成品；成功则镜像到下载目录并汇报一条日志。
     */
    private fun saveStream(tag: String, input: InputStream, src: String): String {
        val dir = unpackDir()
        val name = "${stamp()}-$tag-${src.substringAfterLast('/').replace('.', '_')}.dex"
        val f = File(dir, name)
        var written = 0L
        return try {
            FileOutputStream(f).use { out ->
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    written += n
                }
            }
            if (written < Const.UNPACK_MIN_DEX) {
                runCatching { f.delete() }
                return ""
            }
            // 镜像到下载目录（无 Root 也能取走；createBinaryFile 内部流式拷贝）
            val ctx = HookEnv.context
            if (ctx != null) {
                MediaStoreIo.createBinaryFile(
                    ctx,
                    "${Const.MIRROR_ROOT}/${HookEnv.effPkg()}/file/${Const.DIR_UNPACK}",
                    name, f
                )
            }
            dumpedCount++
            LogEngine.submit(
                LogRecord(
                    level = "I", kind = "UNPACK",
                    className = "unpack://$tag",
                    methodName = name,
                    params = "来源: $src",
                    result = "${written / 1024}KB"
                ),
                force = true
            )
            name
        } catch (t: Throwable) {
            runCatching { f.delete() }
            lastError = t.toString()
            ""
        }
    }

    // ===== M3 DexFile 拦截 + M4 mCookie 派 =====

    private fun installM3(env: TargetEnv, p: Profile) {
        val wantCookie = Const.UNPACK_COOKIE in p.unpackMethods
        var ok = 0
        // 新签名（API 26+ 隐藏）：DexFile(File, File, int)
        if (hookDexFile(env, java.io.File::class.java, java.io.File::class.java, Integer.TYPE, cookie = wantCookie)) ok++
        // 老签名：DexFile(String, File, int)（deprecated 但壳里仍常见）
        if (hookDexFile(env, String::class.java, java.io.File::class.java, Integer.TYPE, cookie = wantCookie)) ok++
        HookEnv.diag("运行时插入 M3/M4：DexFile 拦截已挂载 $ok/2 个签名（mCookie 派=${wantCookie}）")
    }

    private fun hookDexFile(
        env: TargetEnv,
        vararg sig: Class<*>,
        cookie: Boolean
    ): Boolean = Hookers.hookByName(
        "dalvik.system.DexFile", env.classLoader,
        object : HookCallback() {
            override fun after(param: HookParam) {
                // 本回调跑在类加载线程上——应用启动期那常常就是主线程。
                // 旧版在这里整读 dex / 还原内存 dex，直接把应用卡成白屏；
                // 现在只取参数，重活全部丢后台 IO 线程。
                val dexFile = param.thisObject
                val src = when (val a0 = param.args?.getOrNull(0)) {
                    is java.io.File -> a0.absolutePath
                    is String -> a0
                    else -> ""
                }
                if (src.isBlank() && !(cookie && dexFile != null)) return
                ioWorker.execute {
                    runCatching {
                        if (src.isNotBlank()) {
                            val key = "M3|$src"
                            if (seenPaths.add(key)) capturePath(key, src, "M3")
                        }
                        if (cookie && dexFile != null) McookieHunter.dumpFromDexFile(dexFile, ::save)
                    }
                }
            }
        },
        "<init>", *sig
    )

    /** 主动跑一轮 M1（供悬浮窗/命令手动触发） */
    fun runScanNow(): Int {
        val hits = MemScan.scanOnce(unpackDir(), "M1")
        hits.forEach { MemScan.reportHit(HookEnv.effPkg(), "M1", it) }
        return hits.size
    }

    fun stats(): String = "已 dump $dumpedCount 个 dex（M1 扫描 $scanRounds 轮）"
}

/**
 * M4 mCookie 派：从 DexFile Java 对象的 mCookie 指针还原 dex。
 *
 * mCookie 是 native 层 art::DexFile 对象指针。多数 Android 版本里该对象头部布局为：
 *   +0  begin_（dex 数据起始地址）
 *   +8  size_（dex 长度）
 * 版本间有差异，因此不盲信布局：按布局读出 (begin, size) 后**必须通过 DEX 魔数校验**，
 * 通过才 dump；不通过则在 cookie 附近窗口内搜魔数兜底（结合 [MemScan] 的搜索逻辑）。
 */
internal object McookieHunter {

    fun dumpFromDexFile(dexFile: Any, save: (String, ByteArray, String) -> String) {
        val cookies = readCookies(dexFile) ?: return
        for (c in cookies) {
            if (c <= 0L) continue
            // 尝试布局直读
            val head = MemScan.readAt(c, 64)
            if (head != null && head.size >= 16) {
                val begin = readLong(head, 0)
                val size = readLong(head, 8)
                if (plausible(begin, size)) {
                    val data = MemScan.readAt(begin, size.toInt())
                    if (data != null && hasMagic(data)) {
                        save("M4", data, "mCookie@0x${java.lang.Long.toHexString(c)}")
                        continue
                    }
                }
            }
            // 兜底：cookie 前后 1MB 窗口搜魔数
            // P1-5 修复：findMagic 必须传 base（窗口的起始绝对地址）。
            // 旧实现漏传，回调拿到的 addr 是缓冲内偏移（几百 KB 级），
            // 随后 MemScan.readAt(addr, len) 按小偏移量读内存——要么读不到、
            // 要么读到无关内存被 hasMagic 拒掉，「布局不符时用魔数校验兜底」这条
            // 保险丝实际是断的。
            val winStart = (c - 0x100000).coerceAtLeast(0x1000L)
            val around = MemScan.readAt(winStart, 0x200000)
            if (around != null) {
                findMagic(around, winStart) { addr, len ->
                    val data = MemScan.readAt(addr, len.toInt())
                    if (data != null && hasMagic(data)) {
                        save("M4", data, "mCookie附近@0x${java.lang.Long.toHexString(addr)}")
                    }
                }
            }
        }
    }

    /** 反射读 mCookie：long / long[] / int[]（老版本）都兼容 */
    private fun readCookies(dexFile: Any): LongArray? {
        return try {
            val f = dexFile.javaClass.getDeclaredField("mCookie").apply { isAccessible = true }
            when (val v = f.get(dexFile)) {
                is Long -> longArrayOf(v)
                is LongArray -> v
                is IntArray -> LongArray(v.size) { v[it].toLong() and 0xFFFFFFFFL }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun plausible(begin: Long, size: Long): Boolean =
        begin > 0x1000L && begin < 0x7FFF_FFFF_FFFFL &&
                size >= Const.UNPACK_MIN_DEX && size <= Const.UNPACK_MAX_DEX

    private fun hasMagic(data: ByteArray): Boolean =
        data.size >= 8 && MemScan.DEX_MAGIC.indices.all { data[it] == MemScan.DEX_MAGIC[it] }

    private fun readLong(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
                ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24) or
                ((b[o + 4].toLong() and 0xFF) shl 32) or ((b[o + 5].toLong() and 0xFF) shl 40) or
                ((b[o + 6].toLong() and 0xFF) shl 48) or ((b[o + 7].toLong() and 0xFF) shl 56)

    /** 在缓冲里搜魔数，按 DEX 头 size 字段回调 (绝对地址, 长度) */
    private inline fun findMagic(buf: ByteArray, base: Long = 0L, onHit: (Long, Long) -> Unit) {
        var i = 0
        while (i <= buf.size - 40) {
            if (hasMagicAt(buf, i)) {
                val size = readLong(buf, i + 32)
                if (size in Const.UNPACK_MIN_DEX..Const.UNPACK_MAX_DEX) {
                    onHit(base + i, size)
                    i += size.toInt().coerceAtLeast(8)
                    continue
                }
            }
            i++
        }
    }

    private fun hasMagicAt(b: ByteArray, i: Int): Boolean =
        MemScan.DEX_MAGIC.indices.all { b[i + it] == MemScan.DEX_MAGIC[it] }
}
