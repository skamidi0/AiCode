package com.aicode.feature.dexforge.domain

import android.content.Context

/** DEXFORGE 工作台本地设置；只影响手动界面默认值，Agent 工具参数优先于这里。 */
class DexForgeSettingsRepository(context: Context) {
    private val prefs = context.getSharedPreferences("dexforge_settings", Context.MODE_PRIVATE)

    var targetPackage: String
        get() = prefs.getString(KEY_TARGET_PACKAGE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TARGET_PACKAGE, value.trim()).apply()

    var engine: String
        get() = prefs.getString(KEY_ENGINE, DexForgeEngine.AUTO.id).orEmpty()
        set(value) = prefs.edit().putString(KEY_ENGINE, value).apply()

    var waitSeconds: Int
        get() = prefs.getInt(KEY_WAIT_SECONDS, 8).coerceIn(1, 60)
        set(value) = prefs.edit().putInt(KEY_WAIT_SECONDS, value.coerceIn(1, 60)).apply()

    var rounds: Int
        get() = prefs.getInt(KEY_ROUNDS, 1).coerceIn(1, 3)
        set(value) = prefs.edit().putInt(KEY_ROUNDS, value.coerceIn(1, 3)).apply()

    var launchIfNeeded: Boolean
        get() = prefs.getBoolean(KEY_LAUNCH, true)
        set(value) = prefs.edit().putBoolean(KEY_LAUNCH, value).apply()

    var export: Boolean
        get() = prefs.getBoolean(KEY_EXPORT, true)
        set(value) = prefs.edit().putBoolean(KEY_EXPORT, value).apply()

    var dumpSo: Boolean
        get() = prefs.getBoolean(KEY_SO, false)
        set(value) = prefs.edit().putBoolean(KEY_SO, value).apply()

    var includeSystemApps: Boolean
        get() = prefs.getBoolean(KEY_SYSTEM, false)
        set(value) = prefs.edit().putBoolean(KEY_SYSTEM, value).apply()

    var maxScanMb: Int
        get() = prefs.getInt(KEY_MAX_SCAN_MB, 128).coerceIn(16, 1024)
        set(value) = prefs.edit().putInt(KEY_MAX_SCAN_MB, value.coerceIn(16, 1024)).apply()

    var fridaScript: String
        get() = prefs.getString(KEY_FRIDA_SCRIPT, DexForgeFridaEngine.SCRIPT_NAMES.first()).orEmpty()
        set(value) = prefs.edit().putString(KEY_FRIDA_SCRIPT, value).apply()

    var strongCapture: Boolean
        get() = prefs.getBoolean(KEY_STRONG_CAPTURE, true)
        set(value) = prefs.edit().putBoolean(KEY_STRONG_CAPTURE, value).apply()

    var pollIntervalMs: Int
        get() = prefs.getInt(KEY_POLL_INTERVAL_MS, 800).coerceIn(0, 10_000)
        set(value) = prefs.edit().putInt(KEY_POLL_INTERVAL_MS, value.coerceIn(0, 10_000)).apply()

    var fridaDownloadSource: String
        get() = prefs.getString(KEY_FRIDA_DOWNLOAD_SOURCE, DexForgeFridaEngine.DOWNLOAD_OFFICIAL).orEmpty().ifBlank { DexForgeFridaEngine.DOWNLOAD_OFFICIAL }
        set(value) = prefs.edit().putString(KEY_FRIDA_DOWNLOAD_SOURCE, value.ifBlank { DexForgeFridaEngine.DOWNLOAD_OFFICIAL }).apply()

    var soFilter: String
        get() = prefs.getString(KEY_SO_FILTER, "libapp.so").orEmpty()
        set(value) = prefs.edit().putString(KEY_SO_FILTER, value.trim()).apply()

    var probeMode: String
        get() = prefs.getString(KEY_PROBE_MODE, "auto").orEmpty().ifBlank { "auto" }
        set(value) {
            val normalized = if (value.trim().lowercase() == "uprobe" || value.trim().lowercase() == "maps-only") {
                value.trim().lowercase()
            } else "auto"
            prefs.edit().putString(KEY_PROBE_MODE, normalized).apply()
        }

    var ebpfMapsFallback: Boolean
        get() = prefs.getBoolean(KEY_EBPF_MAPS_FALLBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_EBPF_MAPS_FALLBACK, value).apply()

    fun toRequest(packageName: String): DexForgeRequest = DexForgeRequest(
        packageName = packageName,
        engine = DexForgeEngine.fromId(engine),
        waitSeconds = waitSeconds,
        rounds = rounds,
        launchIfNeeded = launchIfNeeded,
        export = export,
        dumpSo = dumpSo,
        maxScanMb = maxScanMb,
        includeSystemApps = includeSystemApps,
        fridaScript = fridaScript,
        strongCapture = strongCapture,
        pollIntervalMs = pollIntervalMs,
        soFilter = soFilter,
        probeMode = probeMode,
        ebpfMapsFallback = ebpfMapsFallback
    )

    private companion object {
        const val KEY_TARGET_PACKAGE = "dexforge_target_package"
        const val KEY_ENGINE = "dexforge_engine"
        const val KEY_WAIT_SECONDS = "dexforge_wait_seconds"
        const val KEY_ROUNDS = "dexforge_rounds"
        const val KEY_LAUNCH = "dexforge_launch_if_needed"
        const val KEY_EXPORT = "dexforge_export"
        const val KEY_SO = "dexforge_dump_so"
        const val KEY_SYSTEM = "dexforge_include_system_apps"
        const val KEY_MAX_SCAN_MB = "dexforge_max_scan_mb"
        const val KEY_FRIDA_SCRIPT = "dexforge_frida_script"
        const val KEY_STRONG_CAPTURE = "dexforge_strong_capture"
        const val KEY_POLL_INTERVAL_MS = "dexforge_poll_interval_ms"
        const val KEY_FRIDA_DOWNLOAD_SOURCE = "dexforge_frida_download_source"
        const val KEY_SO_FILTER = "dexforge_so_filter"
        const val KEY_PROBE_MODE = "dexforge_probe_mode"
        const val KEY_EBPF_MAPS_FALLBACK = "dexforge_ebpf_maps_fallback"
    }
}
