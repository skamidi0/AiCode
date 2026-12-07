package com.aicode.feature.browser.domain

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel

/**
 * 插件宿主 API 与内置浏览器面板之间的单消费者队列。
 *
 * 插件页面运行在 WebView 中，不能直接切换 Activity 的 Compose 右栏状态；
 * 因此“打开内置浏览器”先投递到总线，再由 MainActivity 侧消费并切换面板或全屏路由。
 */
sealed interface BrowserOpenRequest {

    /** 打开浏览器面板并导航到 [url]；[newTab] 为 true 时新开标签页。 */
    data class Open(
        val url: String,
        val newTab: Boolean = false
    ) : BrowserOpenRequest
}

@Singleton
class BrowserOpenRequestBus @Inject constructor() {

    private val channel = Channel<BrowserOpenRequest>(capacity = MAX_QUEUED_REQUESTS)
    private val consumers = mutableSetOf<String>()

    val isAttached: Boolean
        get() = synchronized(consumers) { consumers.isNotEmpty() }

    fun attach(consumerId: String) {
        synchronized(consumers) { consumers.add(consumerId) }
    }

    fun detach(consumerId: String) {
        synchronized(consumers) {
            consumers.remove(consumerId)
            if (consumers.isEmpty()) {
                while (channel.tryReceive().isSuccess) {
                    // 清空残留请求，避免旧请求被新消费者消费。
                }
            }
        }
    }

    fun submit(request: BrowserOpenRequest): Boolean = synchronized(consumers) {
        if (consumers.isEmpty()) false else channel.trySend(request).isSuccess
    }

    suspend fun receive(): BrowserOpenRequest = channel.receive()

    private companion object {
        const val MAX_QUEUED_REQUESTS = 16
    }
}
