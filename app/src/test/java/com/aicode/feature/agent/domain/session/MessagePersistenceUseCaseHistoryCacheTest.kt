package com.aicode.feature.agent.domain.session

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.domain.model.AgentMessage
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 上下文历史缓存按会话数 LRU 淘汰。缓存只是可重建的读模型；进行中的流程若已取得列表引用，
 * 淘汰 map 条目不会修改或取消该列表。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class MessagePersistenceUseCaseHistoryCacheTest {
    private lateinit var db: AgentDatabase
    private lateinit var dao: AgentMessageDao
    private lateinit var useCase: MessagePersistenceUseCase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AgentDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.agentMessageDao()
        useCase = MessagePersistenceUseCase(dao, db)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun buildHistory_reusesCachedListAndEvictsLeastRecentlyUsedSessions() = runTest {
        repeat(5) { i ->
            dao.insert(
                AgentMessageEntity(
                    id = "m${i + 1}",
                    sessionId = "s${i + 1}",
                    role = "USER",
                    content = "c${i + 1}",
                    timestamp = (i + 1).toLong()
                )
            )
        }
        db.invalidationTracker.refreshVersionsSync()

        val activeHistory = useCase.buildHistory("s1", "pending")
        assertSame("同版本同 marker 必须复用缓存", activeHistory, useCase.buildHistory("s1", "pending"))

        (2..5).forEach { useCase.buildHistory("s$it", "pending") }

        val rebuilt = useCase.buildHistory("s1", "pending")
        assertNotSame("超出上限后最早使用的会话必须被淘汰并重建", activeHistory, rebuilt)
        assertEquals(activeHistory, rebuilt)
        val activeContents = activeHistory.map { message ->
            require(message is AgentMessage.UserMessage) { "expected user history message" }
            message.content
        }
        assertEquals("淘汰缓存不能修改已交给活动流程的不可变列表", listOf("c1"), activeContents)

        val latest = useCase.buildHistory("s5", "pending")
        assertSame("最近使用的会话仍在缓存中", latest, useCase.buildHistory("s5", "pending"))
    }
}
