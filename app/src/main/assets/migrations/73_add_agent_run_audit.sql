-- 73: Agent 循环审计持久化（G2 续段记录 / G4 副作用台账）+ 消息、会话表审计列。
-- 仅使用 CREATE TABLE IF NOT EXISTS 与 ALTER TABLE ADD COLUMN；不 DROP / RENAME 重建既有表，
-- 旧会话升级后历史不丢失，新增列对存量行取安全默认值。

-- 续段记录：每轮进入下一次 LLM 调用落一条，按 sessionId + iteration 回放。
CREATE TABLE IF NOT EXISTS agent_continuation_records (
    id TEXT NOT NULL PRIMARY KEY,
    sessionId TEXT NOT NULL,
    runId TEXT NOT NULL,
    iteration INTEGER NOT NULL,
    reasonCode TEXT NOT NULL,
    callId TEXT,
    latestStateSummary TEXT,
    inputTokens INTEGER NOT NULL,
    outputTokens INTEGER NOT NULL,
    elapsedMillis INTEGER NOT NULL,
    budgetSnapshotJson TEXT,
    terminalReasonCode TEXT,
    createdAt INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS index_agent_continuation_records_sessionId ON agent_continuation_records(sessionId);
CREATE INDEX IF NOT EXISTS index_agent_continuation_records_runId ON agent_continuation_records(runId);

-- 副作用台账：工具动作登记、终态回填与防重放依据。
CREATE TABLE IF NOT EXISTS tool_side_effect_ledger (
    id TEXT NOT NULL PRIMARY KEY,
    sessionId TEXT NOT NULL,
    runId TEXT NOT NULL,
    callId TEXT NOT NULL,
    toolName TEXT NOT NULL,
    argsHash TEXT NOT NULL,
    resourceRefsJson TEXT NOT NULL,
    natureCode TEXT NOT NULL,
    statusCode TEXT NOT NULL,
    resultPaired INTEGER NOT NULL,
    resultSummary TEXT,
    replayOfCallId TEXT,
    createdAt INTEGER NOT NULL,
    finishedAt INTEGER
);

CREATE INDEX IF NOT EXISTS index_tool_side_effect_ledger_sessionId ON tool_side_effect_ledger(sessionId);
CREATE INDEX IF NOT EXISTS index_tool_side_effect_ledger_callId ON tool_side_effect_ledger(callId);
CREATE INDEX IF NOT EXISTS index_tool_side_effect_ledger_toolName_argsHash ON tool_side_effect_ledger(toolName, argsHash);

-- 消息表：续段原因、迭代号、终止原因码。iteration 非空，存量行默认 0。
ALTER TABLE agent_messages ADD COLUMN continuationReason TEXT;
ALTER TABLE agent_messages ADD COLUMN iteration INTEGER NOT NULL DEFAULT 0;
ALTER TABLE agent_messages ADD COLUMN terminalReasonCode TEXT;

-- 会话表：最近一次运行的终止原因码与补充说明。
ALTER TABLE chat_sessions ADD COLUMN lastStopReasonCode TEXT;
ALTER TABLE chat_sessions ADD COLUMN lastStopReasonDetail TEXT;
