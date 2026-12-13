package com.aicode.feature.reverse.triage

import java.io.File
import java.util.zip.ZipFile

data class NativeLib(
    val abi: String,
    val name: String,
    val size: Long,
    val jniSymbols: List<String> = emptyList(),
    val flags: List<String> = emptyList()
)

data class FingerprintResult(
    val framework: String,
    val frameworkEvidence: List<String>,
    val httpStack: List<String>,
    val diFrameworks: List<String>,
    val serialization: List<String>,
    val thirdPartySdks: List<String>,
    val nativeLibs: List<NativeLib>,
    val obfuscationLevel: String,
    val obfuscationScore: Int,
    val apkCount: Int,
    val dexCount: Int,
    val recommendations: List<String>
)

data class FingerprintOutput(
    val fingerprint: FingerprintResult,
    val strings: List<String>
)

/**
 * 纯 Kotlin 样本指纹识别：基于 ZIP 条目与 DEX 字符串特征，判断框架、网络栈、DI、序列化、
 * 原生库和混淆程度。这里只做静态线索归类，不把规则命中表述为运行时事实。
 */
object ApkFingerprint {

    private const val MAX_DEX_SCAN_BYTES = 3L * 1024 * 1024
    private const val MAX_NATIVE_SCAN_BYTES = 1L * 1024 * 1024
    private const val MAX_STRING_TOKENS = 3000
    private const val MAX_TOKEN_LENGTH = 100

    private data class Marker(val label: String, val patterns: List<String>)

    private val frameworkMarkers = listOf(
        Marker("Flutter", listOf("libflutter.so", "libapp.so", "flutter_assets")),
        Marker("React Native", listOf("libhermes.so", "index.android.bundle", "libreactnativejni.so")),
        Marker("Cordova/Capacitor", listOf("assets/www/cordova.js", "assets/www/index.html", "capacitor.config.json")),
        Marker("Xamarin", listOf("libmonodroid.so", "assemblies/")),
        Marker(".NET MAUI", listOf("libmaui.so", "libskia.so")),
        Marker("Jetpack Compose", listOf("androidx/compose/")),
        Marker("Native Java/Kotlin", listOf("kotlin_module", "classes.dex"))
    )

    private val httpMarkers = listOf(
        Marker("Retrofit", listOf("retrofit2/")),
        Marker("OkHttp", listOf("okhttp3/")),
        Marker("Ktor", listOf("io/ktor/")),
        Marker("Apollo GraphQL", listOf("com/apollographql/")),
        Marker("Volley", listOf("com/android/volley/")),
        Marker("HttpURLConnection", listOf("java/net/httpurlconnection"))
    )

    private val diMarkers = listOf(
        Marker("Hilt", listOf("dagger/hilt/")),
        Marker("Dagger", listOf("dagger/", "META-INF/dagger")),
        Marker("Koin", listOf("org/koin/")),
        Marker("javax.inject", listOf("javax/inject/"))
    )

    private val serializationMarkers = listOf(
        Marker("kotlinx.serialization", listOf("kotlinx/serialization/")),
        Marker("Gson", listOf("com/google/gson/")),
        Marker("Moshi", listOf("com/squareup/moshi/")),
        Marker("Jackson", listOf("com/fasterxml/jackson/"))
    )

    private val sdkMarkers = listOf(
        Marker("Firebase", listOf("com/google/firebase/")),
        Marker("Google Play Services", listOf("com/google/android/gms/")),
        Marker("Bugly/Tencent", listOf("com/tencent/bugly/")),
        Marker("Umeng", listOf("com/umeng/")),
        Marker("Alibaba Security", listOf("com/ali/mobisec/")),
        Marker("NetEase Yidun", listOf("com/netease/nis/")),
        Marker("Qihoo 360", listOf("com/qihoo/")),
        Marker("Bangcle", listOf("com/bangcle/")),
        Marker("SecNeo", listOf("com/secneo/"))
    )

    fun analyze(apks: List<ResolvedApk>): FingerprintOutput {
        val entries = mutableListOf<String>()
        val strings = mutableSetOf<String>()
        var dexCount = 0
        val nativeLibs = mutableListOf<NativeLib>()

        apks.forEach { apk ->
            runCatching {
                ZipFile(apk.file).use { zip ->
                    zip.entries().asSequence().forEach { entry ->
                        if (entry.isDirectory) return@forEach
                        entries.add(entry.name)
                        if (entry.name.lowercase().matches(Regex("classes.*\\.dex"))) {
                            dexCount++
                            if (entry.size <= MAX_DEX_SCAN_BYTES && strings.size < MAX_STRING_TOKENS) {
                                zip.getInputStream(entry).use { input ->
                                    strings.addAll(printableTokens(input.readBytes()))
                                }
                            }
                        }
                        if (entry.name.startsWith("lib/") && entry.name.endsWith(".so")) {
                            val parts = entry.name.split('/')
                            if (parts.size >= 3) {
                                var jniSymbols = emptyList<String>()
                                if (entry.size in 0L..MAX_NATIVE_SCAN_BYTES) {
                                    zip.getInputStream(entry).use { input ->
                                        jniSymbols = jniSymbols(input.readBytes())
                                    }
                                }
                                nativeLibs.add(NativeLib(parts[1], parts.last(), entry.size, jniSymbols))
                            }
                        }
                    }
                }
            }
        }

        val lowerEntries = entries.map { it.lowercase() }
        val lowerStrings = strings.map { it.lowercase() }
        val framework = detectFramework(lowerEntries, lowerStrings)
        val frameworkEvidence = frameworkMarkers
            .filter { marker -> marker.patterns.any { p -> contains(lowerEntries, lowerStrings, p) } }
            .map { it.label }
        val http = match(httpMarkers, lowerEntries, lowerStrings)
        val di = match(diMarkers, lowerEntries, lowerStrings)
        val serialization = match(serializationMarkers, lowerEntries, lowerStrings)
        val sdks = match(sdkMarkers, lowerEntries, lowerStrings)
        val obfuscationScore = scoreObfuscation(lowerStrings)
        val obfuscationLevel = when {
            obfuscationScore > 30 -> "High"
            obfuscationScore > 10 -> "Moderate"
            else -> "Low"
        }
        val duplicateKeys = nativeLibs
            .groupingBy { it.name to it.size }
            .eachCount()
            .filterValues { count -> count > 1 }
            .keys
        val abis = nativeLibs.map { it.abi }.toSet()
        val hasArm64 = abis.any { it == "arm64-v8a" }
        val enrichedNativeLibs = nativeLibs.map { lib ->
            val flags = mutableListOf<String>()
            if ((lib.name to lib.size) in duplicateKeys) flags += "duplicate"
            if (lib.size >= 10L * 1024 * 1024) flags += "large"
            if (lib.abi == "arm64-v8a") flags += "arm64"
            if (!hasArm64 && lib.abi != "arm64-v8a") flags += "missing-arm64-abi"
            if (lib.abi == "armeabi-v7a" && !hasArm64) flags += "legacy-32-bit-only"
            lib.copy(flags = flags)
        }

        val fingerprint = FingerprintResult(
            framework = framework,
            frameworkEvidence = frameworkEvidence,
            httpStack = http,
            diFrameworks = di,
            serialization = serialization,
            thirdPartySdks = sdks,
            nativeLibs = enrichedNativeLibs.sortedBy { it.abi + it.name },
            obfuscationLevel = obfuscationLevel,
            obfuscationScore = obfuscationScore,
            apkCount = apks.size,
            dexCount = dexCount,
            recommendations = recommend(framework, sdks, obfuscationLevel)
        )
        return FingerprintOutput(fingerprint, strings.toList())
    }

    private fun detectFramework(entries: List<String>, strings: List<String>): String {
        frameworkMarkers.forEach { marker ->
            if (marker.patterns.any { contains(entries, strings, it) }) return marker.label
        }
        return "Unknown"
    }

    private fun match(markers: List<Marker>, entries: List<String>, strings: List<String>): List<String> {
        return markers.filter { marker ->
            marker.patterns.any { p -> contains(entries, strings, p) }
        }.map { it.label }
    }

    private fun contains(entries: List<String>, strings: List<String>, pattern: String): Boolean {
        return entries.any { it.contains(pattern) } || strings.any { it.contains(pattern) }
    }

    private fun scoreObfuscation(strings: List<String>): Int {
        var score = 0
        strings.forEach { token ->
            if (!token.startsWith("l/")) return@forEach
            val body = token.removePrefix("l/").substringBefore(';')
            val segments = body.split('/')
            if (segments.size >= 2 && segments[0].length <= 2 && segments[1].length <= 2) score++
        }
        return score.coerceAtMost(100)
    }

    private fun printableTokens(bytes: ByteArray): Set<String> {
        val out = LinkedHashSet<String>()
        val current = StringBuilder()
        bytes.forEach { raw ->
            if (out.size >= MAX_STRING_TOKENS) return@forEach
            val value = raw.toInt() and 0xff
            if (value in 32..126) {
                if (current.length < MAX_TOKEN_LENGTH) current.append(value.toChar())
            } else {
                if (current.length >= 4) out.add(current.toString())
                current.clear()
            }
        }
        if (current.length >= 4) out.add(current.toString())
        return out.take(MAX_STRING_TOKENS).toSet()
    }

    private fun jniSymbols(bytes: ByteArray): List<String> {
        return printableTokens(bytes)
            .filter { it.startsWith("Java_") }
            .sorted()
            .take(20)
    }

    private fun recommend(framework: String, sdks: List<String>, obfuscation: String): List<String> {
        val list = mutableListOf<String>()
        when (framework) {
            "Flutter" -> list.add("优先用 Dae 分析 libapp.so / Dart AOT snapshot；R2 检查 libflutter.so 与 JNI 桥。")
            "React Native" -> list.add("先定位 index.android.bundle；Hermes 字节码需要外部反编译工具，DEX 侧只看桥接层。")
            "Cordova/Capacitor" -> list.add("检查 assets/www 下的 JS、HTML 与配置文件，原生 DEX 多为壳层。")
            "Xamarin", ".NET MAUI" -> list.add("托管程序集在 assemblies/ 或 MAUI 绑定层，需要外部 IL 工具链。")
            "Jetpack Compose", "Native Java/Kotlin" -> list.add("用 Ddc 反编译 DEX，DexFinder 检索方法/字段/字符串，DexSQL 查询调用关系。")
            else -> list.add("先跑 Ddc/DexFinder 做 DEX 概览，再按命中的网络栈和 SDK 缩小检索范围。")
        }
        if (sdks.any { it.contains("Security") || it.contains("360") || it.contains("Bangcle") || it.contains("SecNeo") || it.contains("Yidun") }) {
            list.add("命中加固/安全 SDK 线索；静态 DEX 可能只是壳，必要时走 Root 内存 dump 或 LSPosed 取回。")
        }
        if (obfuscation == "High") list.add("混淆程度较高：优先结合 mapping.txt 反混淆 DexFinder 结果，按类包名和字符串定位业务入口。")
        return list
    }
}
