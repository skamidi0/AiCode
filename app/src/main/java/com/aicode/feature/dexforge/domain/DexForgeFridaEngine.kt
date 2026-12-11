package com.aicode.feature.dexforge.domain

import android.content.Context
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Frida 环境探测、脚本推送与注入封装。
 *
 * 只接管设备上已经存在的 frida-server、frida CLI 或 frida-inject；APK 本身不内置 Frida 二进制。
 * 脚本通过 assets 打包，宿主消息回传与二进制保存依赖 Termux/PC 侧的 dexforge_host.py；
 * 工作台在 Frida 无产物时会回退到 Root 原生内存雕刻，避免任务空手结束。
 */
object DexForgeFridaEngine {

    val SCRIPT_NAMES = listOf(
        "01_universal_dexdump.js",
        "02_loader_hook.js",
        "03_packer_360.js",
        "04_so_dump.js",
        "05_antidetect.js",
        "06_vendor_stub.js"
    )

    private val SERVER_CANDIDATES = listOf(
        "/data/local/tmp/frida-server",
        "/data/local/tmp/re.frida.server",
        "/data/adb/modules/frida-server/system/bin/frida-server",
        "/data/data/com.termux/files/usr/bin/frida-server"
    )

    private val CLI_CANDIDATES = listOf(
        "/data/local/tmp/frida",
        "/data/data/com.termux/files/usr/bin/frida",
        "/system/bin/frida"
    )

    private val INJECT_CANDIDATES = listOf(
        "/data/local/tmp/frida-inject",
        "/data/data/com.termux/files/usr/bin/frida-inject"
    )

    fun isValidScript(name: String): Boolean = name.trim() in SCRIPT_NAMES

    suspend fun detect(): DexForgeFridaEnv = withContext(Dispatchers.IO) {
        val serverPath = firstExecutable(SERVER_CANDIDATES)
        val cliPath = firstExecutable(CLI_CANDIDATES)
        val injectPath = firstExecutable(INJECT_CANDIDATES)
        val running = RootShell.run(
            "ps -A -o NAME 2>/dev/null | grep -i frida | grep -v grep",
            10_000L
        ).output.trim().lowercase().contains("frida")
        val version = if (cliPath.isNotBlank()) {
            RootShell.run("${quote(cliPath)} --version 2>/dev/null", 10_000L).output.trim()
        } else ""
        DexForgeFridaEnv(
            serverPath = serverPath,
            cliPath = cliPath,
            injectPath = injectPath,
            running = running,
            version = version
        )
    }

    suspend fun ensureServer(env: DexForgeFridaEnv): DexForgeFridaEnv {
        if (!env.hasServer || env.running) return env
        RootShell.run("nohup ${quote(env.serverPath)} -D >/dev/null 2>&1 &", 10_000L)
        repeat(8) {
            val output = RootShell.run(
                "ps -A -o NAME 2>/dev/null | grep -i frida | grep -v grep",
                5_000L
            ).output.trim().lowercase()
            if (output.contains("frida")) return env.copy(running = true)
            Thread.sleep(500)
        }
        return env.copy(running = false)
    }

    suspend fun writeScript(context: Context, assetName: String): File? = withContext(Dispatchers.IO) {
        if (!isValidScript(assetName)) return@withContext null
        runCatching {
            val dir = File(context.cacheDir, "frida")
            dir.mkdirs()
            val target = File(dir, assetName)
            context.assets.open("dexforge/scripts/$assetName").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target
        }.getOrNull()
    }

    suspend fun pushScript(local: File, remoteName: String): String = withContext(Dispatchers.IO) {
        val remote = "/data/local/tmp/dexforge-$remoteName"
        val result = RootShell.run(
            "cp ${quote(local.absolutePath)} ${quote(remote)} && chmod 644 ${quote(remote)} && echo OK",
            15_000L
        )
        if (result.output.contains("OK")) remote else ""
    }

    suspend fun inject(
        packageName: String,
        pid: Int,
        remoteScript: String,
        env: DexForgeFridaEnv,
        timeoutSeconds: Int
    ): String = withContext(Dispatchers.IO) {
        val timeoutMs = timeoutSeconds.coerceIn(5, 120).toLong() * 1_000L
        val command = when {
            env.hasCli -> "${quote(env.cliPath)} -U -f ${quote(packageName)} -l ${quote(remoteScript)} --no-pause -q 2>&1"
            env.hasInject && pid > 0 -> "${quote(env.injectPath)} -p $pid -s ${quote(remoteScript)} 2>&1"
            else -> return@withContext ""
        }
        RootShell.run(command, timeoutMs).output
    }

    private suspend fun firstExecutable(paths: List<String>): String {
        paths.forEach { path ->
            val result = RootShell.run("[ -x ${quote(path)} ] && echo YES", 8_000L)
            if (result.output.contains("YES")) return path
        }
        return ""
    }

    private fun quote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"
}
