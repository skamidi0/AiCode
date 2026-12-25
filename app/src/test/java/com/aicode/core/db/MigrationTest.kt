package com.aicode.core.db

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.database.AgentDatabaseMigrations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Room 官方迁移测试（Robolectric，JVM 上跑真实的 Android SQLite）。
 *
 * 本容器（Android 宿主上的 PRoot）JVM 加载不了 Robolectric 的 conscrypt native 库
 * （UnsatisfiedLinkError，java.library.path 指向 /data/app、/system 等 Android 路径），
 * 故用 [guardEnvironment] 在非标准 Linux 环境跳过——跳过不算失败；
 * CI（ubuntu x86_64）与普通开发机上真实执行。
 *
 * 历史版本（8~49）的 schema json 当年未导出，[MigrationTestHelper] 只能覆盖
 * 「当前版本及以后」的路径；历史路径的连续/无重复由 [MigrationFilesParseTest] 与
 * scripts/check_migrations.py 双向兜底。
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    private val dbName = "migration-test.db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AgentDatabase::class.java
    )

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    companion object {
        @JvmStatic
        @BeforeClass
        fun guardEnvironment() {
            val androidContainer = File("/system").exists() ||
                System.getProperty("java.library.path")?.contains("/data/app") == true
            assumeTrue("Robolectric 仅支持标准 Linux/CI 环境（当前为 Android PRoot 容器，会 UnsatisfiedLinkError）", !androidContainer)
        }

        val EXPECTED_V72_MESSAGE_COLUMNS = listOf(
            "id",
            "sessionId",
            "role",
            "content",
            "timestamp",
            "toolCallsJson",
            "toolCallId",
            "toolName",
            "toolArgs",
            "isError",
            "reasoning",
            "signature",
            "attachmentsJson",
            "isCompacted",
            "isContextSummary",
            "isCompactionMarker",
            "inputTokens",
            "outputTokens",
            "thinkingBlocksJson",
            "cachedInputTokens",
            "isContextExcluded",
            "compactedBySummaryId",
            "ttfbMillis",
            "generationWindowMillis"
        )

        val EXPECTED_V72_SESSION_COLUMNS = listOf(
            "id",
            "title",
            "createdAt",
            "updatedAt",
            "workspacePath",
            "mode",
            "modeBeforePlan",
            "goal",
            "goalStatus",
            "goalTurnCount",
            "goalStartInputTokens",
            "goalStartOutputTokens",
            "reasoningEffort",
            "fastMode",
            "providerId",
            "model",
            "totalInputTokens",
            "totalOutputTokens",
            "lastInputTokens",
            "isPinned",
            "parentId",
            "subagentType",
            "workflowId",
            "workflowState",
            "backendInstanceId",
            "workspaceId",
            "roleId"
        )
    }

    @Test
    fun open_current_schema_passes_identity_check() {
        helper.createDatabase(dbName, AgentDatabase.SCHEMA_VERSION).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        // 打开即触发 Room 的 identity/schema 校验，entity 与迁移产物不符会抛异常
        db.openHelper.writableDatabase
        db.close()
    }

    /**
     * 非正常降级会留下「user_version 落后于 migration_history」的库：旧版的
     * fallbackToDestructiveMigration 只 DROP Room 实体表再按旧 schema 重建（migration_history
     * 不在实体表之列因而保留），并把 user_version 置回旧值。升级时 Room 会把整条迁移链重放，
     * 历史表写入必须幂等，否则抛 SQLiteConstraintException:
     * UNIQUE constraint failed: migration_history.version。
     */
    @Test
    fun replaying_migrations_with_prerecorded_history_rows() {
        helper.createDatabase(dbName, 50).apply {
            execSQL(
                "CREATE TABLE IF NOT EXISTS migration_history (" +
                        "version INTEGER PRIMARY KEY, script_name TEXT, executed_at INTEGER)"
            )
            for (version in 51..AgentDatabase.SCHEMA_VERSION) {
                execSQL(
                    "INSERT INTO migration_history (version, script_name, executed_at) " +
                            "VALUES ($version, 'prerecorded', 0)"
                )
            }
        }.close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        val columns = mutableSetOf<String>()
        db.openHelper.writableDatabase
            .query("PRAGMA table_info(`ai_providers`)")
            .use { cursor -> while (cursor.moveToNext()) columns += cursor.getString(1) }
        db.close()

        assertTrue(
            "重放迁移应补回 53/54 加入的两列，实际列：$columns",
            columns.containsAll(listOf("scriptParams", "customHeaders"))
        )
    }

    /**
     * 未来新增迁移（51+）时把 @AutoMigration/新迁移加进来后在此补升级用例：
     * createDatabase(50) → 跑迁移数组 → 断言新列/新表存在。
     */
    @Test
    fun migrate_66_to_67_addsFastModeDefaultingOff() {
        helper.createDatabase(dbName, 66).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        var fastModeDefault: String? = null
        db.openHelper.writableDatabase
            .query("PRAGMA table_info(`chat_sessions`)")
            .use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == "fastMode") fastModeDefault = cursor.getString(4)
                }
            }
        db.close()

        assertEquals("迁移 67 应新增默认关闭的 fastMode 列", "0", fastModeDefault)
    }

    @Test
    fun migrate_71_to_72_disables_provider_stream_enabled_by_default() {
        helper.createDatabase(dbName, 71).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        var streamDefault: String? = null
        db.openHelper.writableDatabase
            .query("PRAGMA table_info(`ai_providers`)")
            .use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == "streamEnabled") streamDefault = cursor.getString(4)
                }
            }
        db.close()

        assertEquals("迁移 72 应把 streamEnabled 列默认值改为关闭", "0", streamDefault)
    }

    @Test
    fun migrate_58_to_59_adds_backup_targets() {
        helper.createDatabase(dbName, 58).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        val tables = mutableSetOf<String>()
        db.openHelper.writableDatabase
            .query("SELECT name FROM sqlite_master WHERE type='table'")
            .use { cursor -> while (cursor.moveToNext()) tables += cursor.getString(0) }
        db.close()

        assertTrue(
            "迁移 59 应新增 backup_targets 表，实际表：$tables",
            tables.contains("backup_targets")
        )
    }

    @Test
    fun downgrade_73_to_72_preserves_core_rows_and_removes_audit_objects() {
        assertEquals(73, AgentDatabaseMigrations.DOWNGRADE_73_TO_72.startVersion)
        assertEquals(72, AgentDatabaseMigrations.DOWNGRADE_73_TO_72.endVersion)

        val db = helper.createDatabase(dbName, 73)
        try {
            db.execSQL(
                """
                INSERT INTO agent_messages (
                    id, sessionId, role, content, timestamp, isError,
                    isCompacted, isContextSummary, isCompactionMarker,
                    inputTokens, outputTokens, cachedInputTokens,
                    continuationReason, iteration, terminalReasonCode
                ) VALUES (
                    'message-1', 'session-1', 'USER', '保留的消息正文', 123L, 0,
                    0, 0, 0, 10, 20, 30,
                    'NO_PROGRESS', 7, 'BUDGET_EXCEEDED'
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO chat_sessions (
                    id, title, createdAt, updatedAt, workspacePath, mode,
                    goalTurnCount, goalStartInputTokens, goalStartOutputTokens,
                    reasoningEffort, totalInputTokens, totalOutputTokens,
                    lastInputTokens, isPinned, lastStopReasonCode, lastStopReasonDetail
                ) VALUES (
                    'session-1', '保留的会话', 1L, 2L, '/workspace', 'BUILD',
                    0, 0, 0, 'MEDIUM', 100, 200, 40, 1,
                    'NO_PROGRESS', '停止原因详情'
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO agent_continuation_records (
                    id, sessionId, runId, iteration, reasonCode,
                    inputTokens, outputTokens, elapsedMillis, createdAt
                ) VALUES (
                    'continuation-1', 'session-1', 'run-1', 0, 'NO_PROGRESS',
                    1, 2, 3, 4
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO tool_side_effect_ledger (
                    id, sessionId, runId, callId, toolName, argsHash,
                    resourceRefsJson, natureCode, statusCode, resultPaired, createdAt
                ) VALUES (
                    'ledger-1', 'session-1', 'run-1', 'call-1', 'Bash', 'hash',
                    '[]', 'READ', 'OK', 1, 5
                )
                """.trimIndent()
            )

            AgentDatabaseMigrations.DOWNGRADE_73_TO_72.migrate(db)
            db.execSQL("PRAGMA user_version = 72")

            val messageColumns = columnNames(db, "agent_messages")
            assertEquals(EXPECTED_V72_MESSAGE_COLUMNS, messageColumns)
            assertFalse(messageColumns.contains("continuationReason"))
            assertFalse(messageColumns.contains("iteration"))
            assertFalse(messageColumns.contains("terminalReasonCode"))

            val sessionColumns = columnNames(db, "chat_sessions")
            assertEquals(EXPECTED_V72_SESSION_COLUMNS, sessionColumns)
            assertFalse(sessionColumns.contains("lastStopReasonCode"))
            assertFalse(sessionColumns.contains("lastStopReasonDetail"))

            val messageCount = db.query("SELECT COUNT(*) FROM agent_messages").use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
            assertEquals(1, messageCount)

            db.query(
                """
                SELECT id, sessionId, role, content, timestamp, isContextExcluded
                FROM agent_messages
                """.trimIndent()
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("message-1", cursor.getString(0))
                assertEquals("session-1", cursor.getString(1))
                assertEquals("USER", cursor.getString(2))
                assertEquals("保留的消息正文", cursor.getString(3))
                assertEquals(123L, cursor.getLong(4))
                assertEquals(0, cursor.getInt(5))
            }

            val sessionCount = db.query("SELECT COUNT(*) FROM chat_sessions").use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
            assertEquals(1, sessionCount)

            db.query(
                """
                SELECT id, title, workspacePath, mode, totalInputTokens,
                       totalOutputTokens, isPinned, fastMode
                FROM chat_sessions
                """.trimIndent()
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("session-1", cursor.getString(0))
                assertEquals("保留的会话", cursor.getString(1))
                assertEquals("/workspace", cursor.getString(2))
                assertEquals("BUILD", cursor.getString(3))
                assertEquals(100, cursor.getInt(4))
                assertEquals(200, cursor.getInt(5))
                assertEquals(1, cursor.getInt(6))
                assertEquals(0, cursor.getInt(7))
            }

            val messageColumnInfo = columnInfo(db, "agent_messages").associateBy { it.name }
            assertEquals("INTEGER", messageColumnInfo["isContextExcluded"]?.type)
            assertEquals(1, messageColumnInfo["isContextExcluded"]?.notNull)
            assertEquals("0", messageColumnInfo["isContextExcluded"]?.defaultValue)

            val sessionColumnInfo = columnInfo(db, "chat_sessions").associateBy { it.name }
            assertEquals("INTEGER", sessionColumnInfo["fastMode"]?.type)
            assertEquals(1, sessionColumnInfo["fastMode"]?.notNull)
            assertEquals("0", sessionColumnInfo["fastMode"]?.defaultValue)

            val objects = mutableSetOf<String>()
            db.query(
                """
                SELECT name FROM sqlite_master
                WHERE type IN ('table', 'index')
                """.trimIndent()
            ).use { cursor ->
                while (cursor.moveToNext()) objects += cursor.getString(0)
            }

            assertFalse(objects.contains("agent_continuation_records"))
            assertFalse(objects.contains("tool_side_effect_ledger"))
            assertFalse(objects.contains("index_agent_continuation_records_sessionId"))
            assertFalse(objects.contains("index_agent_continuation_records_runId"))
            assertFalse(objects.contains("index_tool_side_effect_ledger_sessionId"))
            assertFalse(objects.contains("index_tool_side_effect_ledger_callId"))
            assertFalse(objects.contains("index_tool_side_effect_ledger_toolName_argsHash"))
            assertTrue(objects.contains("index_agent_messages_sessionId"))
            assertTrue(objects.contains("index_chat_sessions_workspacePath"))
            assertTrue(objects.contains("index_chat_sessions_backendInstanceId_workspaceId"))
        } finally {
            db.close()
        }
    }

    private fun columnNames(db: SupportSQLiteDatabase, table: String): List<String> {
        val columns = mutableListOf<String>()
        db.query("PRAGMA table_info($table)").use { cursor ->
            while (cursor.moveToNext()) columns += cursor.getString(1)
        }
        return columns
    }

    private fun columnInfo(db: SupportSQLiteDatabase, table: String): List<ColumnInfo> {
        val columns = mutableListOf<ColumnInfo>()
        db.query("PRAGMA table_info($table)").use { cursor ->
            while (cursor.moveToNext()) {
                columns += ColumnInfo(
                    name = cursor.getString(1),
                    type = cursor.getString(2),
                    notNull = cursor.getInt(3),
                    defaultValue = cursor.getString(4)
                )
            }
        }
        return columns
    }

    private data class ColumnInfo(
        val name: String,
        val type: String,
        val notNull: Int,
        val defaultValue: String?
    )
}