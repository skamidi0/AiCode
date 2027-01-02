package com.aicode.feature.agent.data.local.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.presentation.MessageRole
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 聊天分页与导航条查询的轻量投影回归：保留渲染/配对元数据，导航正文只取预览长度。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class AgentMessageDaoUiProjectionTest {
    private lateinit var db: AgentDatabase
    private lateinit var dao: AgentMessageDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AgentDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.agentMessageDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun pagedQuery_mapsUiAndToolPairingColumnsWithoutReplayOnlyJson() = runTest {
        dao.insert(
            AgentMessageEntity(
                id = "a1",
                sessionId = "s",
                role = "ASSISTANT",
                content = "reply",
                timestamp = 1,
                reasoning = "thinking",
                toolCallsJson = """[{"id":"c1","name":"bash","arguments":"{\"command\":\"ls\"}"}]""",
                signature = "replay-only-signature",
                thinkingBlocksJson = """[{"type":"thinking"}]"""
            )
        )
        dao.insert(
            AgentMessageEntity(
                id = "t1",
                sessionId = "s",
                role = "TOOL",
                content = "out",
                timestamp = 2,
                toolCallId = "c1",
                toolName = "bash",
                toolArgs = """{"command":"ls"}""",
                isError = true
            )
        )

        val rows = dao.getMessagesBySessionPaged("s", 30).first()

        assertEquals(listOf("a1", "t1"), rows.map { it.id })
        assertEquals("s", rows[0].sessionId)
        assertEquals("thinking", rows[0].reasoning)
        assertEquals("c1", rows[1].toolCallId)
        assertEquals("bash", rows[1].toolName)
        assertEquals("""{"command":"ls"}""", rows[1].toolArgs)
        assertEquals(true, rows[1].isError)
        assertEquals(MessageRole.TOOL, rows[1].toUIMessage().role)
        assertEquals(true, rows[1].toUIMessage().isError)
    }

    @Test
    fun pagedQuery_returnsLatestLimitRowsInAscendingOrder() = runTest {
        val messages = (1..35).map { i ->
            AgentMessageEntity(
                id = "m$i",
                sessionId = "s",
                role = "USER",
                content = "c$i",
                timestamp = i.toLong()
            )
        }
        dao.insertAll(messages)

        val rows = dao.getMessagesBySessionPaged("s", 30).first()

        assertEquals(30, rows.size)
        assertEquals("m6", rows.first().id)
        assertEquals("m35", rows.last().id)
        assertEquals((6..35).map { it.toLong() }, rows.map { it.timestamp })
    }

    @Test
    fun anchors_returnOnlyContentPreview() = runTest {
        dao.insert(
            AgentMessageEntity(
                id = "u1", sessionId = "s", role = "USER", content = "x".repeat(500), timestamp = 1
            )
        )
        dao.insert(
            AgentMessageEntity(id = "u2", sessionId = "s", role = "USER", content = "short", timestamp = 2)
        )

        val anchors = dao.getUserMessageAnchors("s").first()

        assertEquals(listOf("u1", "u2"), anchors.map { it.id })
        assertEquals(120, anchors[0].content.length)
        assertEquals("short", anchors[1].content)
        assertTrue(dao.getMessagesBySessionPaged("other", 30).first().isEmpty())
    }
}
