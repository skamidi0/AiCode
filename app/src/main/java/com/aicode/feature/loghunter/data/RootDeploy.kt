package com.aicode.feature.loghunter.data

import android.content.Context
import java.io.File

/**
 * Root 注入部署：把运行时 dex、注入器 .so、Pine .so 与 wrap 脚本放进 /data/local/tmp/loghunter/，
 * 再用 `setprop wrap.<包名>` 让该应用启动时通过 wrap 脚本带上 LD_PRELOAD，
 * 从而**在不修改 APK 的前提下**把注入器送进目标进程（能过签名校验，也能 hook 加固壳解开后的真实代码）。
 */
object RootDeploy {

    const val DIR = "/data/local/tmp/loghunter"
    const val DEX = "$DIR/lh_inject.dex"
    const val INJECT_SO = "$DIR/liblh_inject.so"
    const val PINE_SO = "$DIR/libpine.so"
    const val WRAP = "$DIR/wrap.sh"

    private val WRAP_SH =
        "#!/system/bin/sh\nexport LD_PRELOAD=$INJECT_SO\nexec \"\\$@\"\n"

    /** 准备 /data/local/tmp/loghunter 下的全部文件 */
    fun prepare(ctx: Context, disableSelinux: Boolean, log: (String) -> Unit): Boolean {
        val work = File(ctx.cacheDir, "root_inject").apply { mkdirs() }
        val dex = File(work, "lh_inject.dex")
        // root 注入走动态 Hook：需要 Pine 引擎与 Hookers/PineHooker 后端
        // （extraPrefixes 优先级高于默认排除清单，见 ApkInjector.writeRuntimeDex）
        val extra = listOf(
            "Lcom/aicode/feature/loghunter/root/",
            "Ltop/canyie/pine/",
            "Lcom/aicode/feature/loghunter/hook/Hookers;",
            "Lcom/aicode/feature/loghunter/hook/PineHooker;"
        )
        if (!ApkInjector.writeRuntimeDex(ctx, dex, extra, log)) {
            log("抽取运行时 dex 失败")
            return false
        }
        log("运行时 dex 已生成（${dex.length() / 1024} KB）")

        val libDir = ctx.applicationInfo.nativeLibraryDir
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "armeabi-v7a" } ?: "arm64-v8a"
        val injectSo = File("$libDir/liblh_inject.so")
        val pineSo = File("$libDir/libpine.so")
        if (!injectSo.exists()) {
            log("找不到注入器 liblh_inject.so（$libDir）")
            return false
        }
        log("ABI=$abi，注入器 ${injectSo.length()} 字节，Pine ${if (pineSo.exists()) pineSo.length() else 0} 字节")

        val script = File(work, "wrap.sh")
        script.writeText(WRAP_SH)

        val cmds = ArrayList<String>()
        cmds.add("mkdir -p $DIR")
        // P1-10 修复：odex 目录从未创建。InMemoryDexClassLoader 需 API 26+；
        // API 24/25 回退 DexClassLoader 时 odex 目录不存在且对 app 进程不可写，
        // 注入必然失败。这里预创建并放开权限。
        cmds.add("mkdir -p $DIR/odex")
        cmds.add("cp '${dex.absolutePath}' $DEX")
        cmds.add("cp '${injectSo.absolutePath}' $INJECT_SO")
        if (pineSo.exists()) cmds.add("cp '${pineSo.absolutePath}' $PINE_SO")
        cmds.add("cp '${script.absolutePath}' $WRAP")
        cmds.add("chmod -R 755 $DIR")
        // P1-10 修复：注入器跑在目标应用自己的 uid 里，而 $DIR 是 root 属主 755，
        // lh_inject.c 的 write_mark 向 $DIR/.loaded 追加写入恒失败——
        // RootInjectActivity 的「全面自检」却把「标记文件有内容」当作关键信号，
        // 这个信号永远不会出现，自检结论系统性误导。预创建并 chmod 666 +
        // chcon app_data_file，让 app 进程可写（SELinux 放行由 chcon 保证）。
        cmds.add("touch $DIR/.loaded")
        cmds.add("chmod 666 $DIR/.loaded")
        cmds.add("chmod 777 $DIR/odex")
        cmds.add("chcon u:object_r:app_data_file:s0 $DIR/.loaded 2>/dev/null")
        cmds.add("chcon u:object_r:app_data_file:s0 $DIR/odex 2>/dev/null")
        cmds.add("chcon u:object_r:app_data_file:s0 $INJECT_SO 2>/dev/null")
        cmds.add("chcon u:object_r:app_data_file:s0 $PINE_SO 2>/dev/null")
        cmds.add("chcon u:object_r:app_data_file:s0 $DEX 2>/dev/null")
        if (disableSelinux) cmds.add("setenforce 0 2>/dev/null")

        for (c in cmds) {
            val (ok, out) = RootShell.exec(c)
            if (!ok) log("命令失败：$c -> $out")
        }
        val (ok, out) = RootShell.exec("ls -l $DIR")
        log(if (ok) "目录内容：\n$out" else "读取目录失败：$out")
        return ok
    }

    fun enable(pkg: String, log: (String) -> Unit): Boolean {
        val (ok, out) = RootShell.exec("setprop wrap.$pkg $WRAP; getprop wrap.$pkg")
        log(if (ok) "已设置 wrap.$pkg = $WRAP" else "设置失败：$out")
        val (ok2, out2) = RootShell.exec("am force-stop $pkg")
        log(if (ok2) "已停止 $pkg，下次启动即会注入" else "停止失败：$out2")
        return ok
    }

    fun disable(pkg: String, log: (String) -> Unit): Boolean {
        val (ok, out) = RootShell.exec("setprop wrap.$pkg \"\"; am force-stop $pkg; getprop wrap.$pkg")
        log(if (ok) "已取消 $pkg 的注入" else "取消失败：$out")
        return ok
    }

    fun status(pkg: String): String {
        val (_, out) = RootShell.exec("getprop wrap.$pkg; ls $DIR 2>/dev/null")
        return out
    }

    fun restart(pkg: String, log: (String) -> Unit) {
        RootShell.forceStop(pkg)
        Thread.sleep(600)
        val (ok, out) = RootShell.launch(pkg)
        log(if (ok) "已重启 $pkg" else "重启失败：$out")
    }
}
