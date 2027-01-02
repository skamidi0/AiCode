package com.aicode.feature.agent.presentation

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatHistoryPaginationTest {
    @Test
    fun nextLoadLimit_growsWithBoundedStepAndCapsAt1500() {
        assertEquals(45, ChatHistoryPagination.nextLoadLimit(30))
        assertEquals(90, ChatHistoryPagination.nextLoadLimit(60))
        assertEquals(120, ChatHistoryPagination.nextLoadLimit(80))

        var limit = 30
        val seen = mutableSetOf(limit)
        repeat(100) {
            limit = ChatHistoryPagination.nextLoadLimit(limit)
            seen += limit
            if (limit == ChatHistoryPagination.MAX_MESSAGE_LIMIT) return@repeat
        }
        assertEquals(ChatHistoryPagination.MAX_MESSAGE_LIMIT, limit)
        assertEquals(ChatHistoryPagination.MAX_MESSAGE_LIMIT, ChatHistoryPagination.nextLoadLimit(limit))
        assertEquals(true, seen.all { it <= ChatHistoryPagination.MAX_MESSAGE_LIMIT })
    }

    @Test
    fun locateLimit_keepsCurrentWhenEnoughAndClampsLargeSearchPosition() {
        assertEquals(30, ChatHistoryPagination.locateLimit(10, 30))
        assertEquals(120, ChatHistoryPagination.locateLimit(120, 30))
        assertEquals(
            ChatHistoryPagination.MAX_MESSAGE_LIMIT,
            ChatHistoryPagination.locateLimit(5000, 30)
        )
        assertEquals(
            ChatHistoryPagination.MAX_MESSAGE_LIMIT,
            ChatHistoryPagination.locateLimit(5000, ChatHistoryPagination.MAX_MESSAGE_LIMIT)
        )
    }
}
