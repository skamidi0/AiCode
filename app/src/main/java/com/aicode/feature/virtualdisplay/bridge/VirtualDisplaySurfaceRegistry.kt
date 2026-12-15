package com.aicode.feature.virtualdisplay.bridge

import android.view.Surface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 跨进程 Surface 临时登记表。
 *
 * 主进程把 ImageReader 的 Surface 以一次性随机 token 寄存；Root（uid 0）或 Shizuku（shell uid 2000）
 * 特权子进程经 [VirtualDisplaySurfaceProvider] 取回 Parcelable Surface，在系统权限下创建受信任 VirtualDisplay。
 * 普通应用进程内自行创建 VirtualDisplay 的通道不在本登记表覆盖范围内。
 */
internal object VirtualDisplaySurfaceRegistry {
    private data class Entry(
        val surface: Surface,
        val createdAtMs: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    private const val TOKEN_TTL_MS = 25_000L

    fun register(surface: Surface): String {
        pruneExpired()
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(surface, System.currentTimeMillis())
        return token
    }

    fun consume(token: String): Surface? {
        pruneExpired()
        val entry = entries.remove(token) ?: return null
        if (System.currentTimeMillis() - entry.createdAtMs > TOKEN_TTL_MS) return null
        return entry.surface.takeIf { it.isValid }
    }

    fun unregister(token: String) {
        entries.remove(token)
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        entries.entries.removeIf { (_, entry) -> now - entry.createdAtMs > TOKEN_TTL_MS }
    }
}
