package com.aicode.feature.agent.data.local.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aicode.core.util.FileLogger

/**
 * AgentDatabase 无法由 [com.aicode.core.db.MigrationLoader] 表达的降级迁移。
 *
 * 文件式 MigrationLoader 只生成 `version - 1 -> version` 的升级路径；降级必须显式注册，
 * 避免把 73 的升级脚本误当成 73 -> 72 降级脚本执行。
 */
object AgentDatabaseMigrations {
    private const val TAG = "MigrationLoader"

    const val DOWNGRADE_73_TO_72_FROM = 73
    const val DOWNGRADE_73_TO_72_TO = 72

    /**
     * 73 -> 72 数据保留降级：
     *
     * - 删除 73 新增的续段记录与副作用台账表；
     * - 将 `agent_messages`、`chat_sessions` 重建为 72.json 的精确列结构，
     *   复制旧列数据后再删除 73 新增列；
     * - minSdk 26 不支持 `ALTER TABLE DROP COLUMN`，因此使用 create-new / insert / rename。
     *
     * `migration_history` 中的 73 记录保留；再次升级时 73 脚本会重新创建已删除的表和列，
     * 且 FileMigration 使用 `INSERT OR REPLACE` 记录历史，不会因历史行存在而跳过 SQL。
     */
    @JvmField
    val DOWNGRADE_73_TO_72: Migration = object : Migration(
        DOWNGRADE_73_TO_72_FROM,
        DOWNGRADE_73_TO_72_TO
    ) {
        override fun migrate(db: SupportSQLiteDatabase) {
            FileLogger.w(
                TAG,
                "Applying explicit data-preserving downgrade 73 -> 72: " +
                    "rebuild agent_messages/chat_sessions and remove v73 audit tables"
            )

            db.beginTransaction()
            try {
                dropV73AuditTables(db)
                rebuildAgentMessagesToV72(db)
                rebuildChatSessionsToV72(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun dropV73AuditTables(db: SupportSQLiteDatabase) {
        db.execSQL("DROP INDEX IF EXISTS index_agent_continuation_records_sessionId")
        db.execSQL("DROP INDEX IF EXISTS index_agent_continuation_records_runId")
        db.execSQL("DROP TABLE IF EXISTS agent_continuation_records")

        db.execSQL("DROP INDEX IF EXISTS index_tool_side_effect_ledger_sessionId")
        db.execSQL("DROP INDEX IF EXISTS index_tool_side_effect_ledger_callId")
        db.execSQL("DROP INDEX IF EXISTS index_tool_side_effect_ledger_toolName_argsHash")
        db.execSQL("DROP TABLE IF EXISTS tool_side_effect_ledger")
    }

    private fun rebuildAgentMessagesToV72(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS agent_messages_new")
        db.execSQL(
            """
            CREATE TABLE agent_messages_new (
                `id` TEXT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `role` TEXT NOT NULL,
                `content` TEXT NOT NULL,
                `timestamp` INTEGER NOT NULL,
                `toolCallsJson` TEXT,
                `toolCallId` TEXT,
                `toolName` TEXT,
                `toolArgs` TEXT,
                `isError` INTEGER NOT NULL,
                `reasoning` TEXT,
                `signature` TEXT,
                `attachmentsJson` TEXT,
                `isCompacted` INTEGER NOT NULL,
                `isContextSummary` INTEGER NOT NULL,
                `isCompactionMarker` INTEGER NOT NULL,
                `inputTokens` INTEGER NOT NULL,
                `outputTokens` INTEGER NOT NULL,
                `thinkingBlocksJson` TEXT,
                `cachedInputTokens` INTEGER NOT NULL,
                `isContextExcluded` INTEGER NOT NULL DEFAULT 0,
                `compactedBySummaryId` TEXT,
                `ttfbMillis` INTEGER,
                `generationWindowMillis` INTEGER,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )

        val columns = AGENT_MESSAGES_V72_COLUMNS.joinToString(", ")
        db.execSQL(
            "INSERT INTO agent_messages_new ($columns) " +
                "SELECT $columns FROM agent_messages"
        )

        db.execSQL("DROP TABLE agent_messages")
        db.execSQL("ALTER TABLE agent_messages_new RENAME TO agent_messages")
        db.execSQL(
            "CREATE INDEX index_agent_messages_sessionId ON agent_messages (`sessionId`)"
        )
    }

    private fun rebuildChatSessionsToV72(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS chat_sessions_new")
        db.execSQL(
            """
            CREATE TABLE chat_sessions_new (
                `id` TEXT NOT NULL,
                `title` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                `workspacePath` TEXT NOT NULL,
                `mode` TEXT NOT NULL,
                `modeBeforePlan` TEXT,
                `goal` TEXT,
                `goalStatus` TEXT,
                `goalTurnCount` INTEGER NOT NULL,
                `goalStartInputTokens` INTEGER NOT NULL,
                `goalStartOutputTokens` INTEGER NOT NULL,
                `reasoningEffort` TEXT NOT NULL,
                `fastMode` INTEGER NOT NULL DEFAULT 0,
                `providerId` TEXT,
                `model` TEXT,
                `totalInputTokens` INTEGER NOT NULL,
                `totalOutputTokens` INTEGER NOT NULL,
                `lastInputTokens` INTEGER NOT NULL,
                `isPinned` INTEGER NOT NULL,
                `parentId` TEXT,
                `subagentType` TEXT,
                `workflowId` TEXT,
                `workflowState` TEXT,
                `backendInstanceId` TEXT,
                `workspaceId` TEXT,
                `roleId` TEXT,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )

        val columns = CHAT_SESSIONS_V72_COLUMNS.joinToString(", ")
        db.execSQL(
            "INSERT INTO chat_sessions_new ($columns) " +
                "SELECT $columns FROM chat_sessions"
        )

        db.execSQL("DROP TABLE chat_sessions")
        db.execSQL("ALTER TABLE chat_sessions_new RENAME TO chat_sessions")
        db.execSQL(
            "CREATE INDEX index_chat_sessions_workspacePath ON chat_sessions (`workspacePath`)"
        )
        db.execSQL(
            "CREATE INDEX index_chat_sessions_backendInstanceId_workspaceId " +
                "ON chat_sessions (`backendInstanceId`, `workspaceId`)"
        )
    }

    private val AGENT_MESSAGES_V72_COLUMNS = listOf(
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

    private val CHAT_SESSIONS_V72_COLUMNS = listOf(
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
