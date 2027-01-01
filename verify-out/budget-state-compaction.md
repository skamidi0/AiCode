# 运行预算超限（历史消息字符数）可恢复压缩修复报告

- 分支：`feature/axml-patch-phase2`（镜像分支 `custom-axml-patch-phase2`）
- 起始 HEAD：`1feb0237b5541d1f22a2ff12e1618724812eac7c`（文档 CI 已 success）
- 本次最终 HEAD：`1691cf277b3b7a13cca81e61aa6dd11062849159`
- 提交序列：
  - `d8d22209fed66273fea900b8eb188147a9d65860` 新增 `StateBudgetGuard`、接入 G7、新增错误码与回归测试、CI 过滤
  - `6b3547b137fbe10dda4f26c1e21c2220263045c8` 修复嵌套消息类导入（首次 CI 编译失败）
  - `1691cf277b3b7a13cca81e61aa6dd11062849159` 修正小阈值单测的保留窗口/触发条件
- 绿色 CI：Run `53128283315`（build-arm64-skimd，job `164518768194`），
  https://github.com/skamidi0/AiCode/actions/runs/53128283315 ，结论 **success**（2027-01-01 19:14）。
- 失败前置 Run：`53127367109`（`d8d22209`），根因是把 `AgentMessage` 的嵌套 data class
  （`UserMessage/AssistantMessage/ToolResultMessage`）当成顶层类导入，57 个 `Unresolved reference`，
  已由 `6b3547b1` 修复；非产品逻辑缺陷。

> 本报告为新增文件，未覆盖/删除工作树中既有的 `verify-out/axml-patch-phase2.md`、
> `verify-out/smali-apk-export-phase1.md` 修改及任何未跟踪产物。

## 1. 问题定位（真实文件 / 函数 / 字段）

报错文案“运行预算超限：状态大小（历史消息字符数）超过上限，流程已停止。”唯一产生点：

- `app/src/main/java/com/aicode/feature/agent/domain/workflow/StatefulAgentWorkflow.kt`
  - `budgetViolation(snapshot)`：`snapshot.stateChars > MAX_STATE_CHARS`（`MAX_STATE_CHARS = 200_000`）
    时返回原因串“状态大小（历史消息字符数）超过上限”。
  - `CallLlm` 效果分支（G7）：每轮 LLM 前构造 `BudgetSnapshot`；命中后直接
    `state.copy(isFinished=true, error=..., errorCode=BUDGET_EXCEEDED_CODE)`，
    调 `persistContinuationRecord(... terminalReasonCode=BUDGET_EXCEEDED_CODE)`、
    `persistSessionStopReason(...)`，置 `terminalRecordPersisted=true` 并 `break`。
    即**原实现没有任何“先本地压缩再继续”的路径**，也没有备份/恢复引用。
  - `estimateStateChars(messages)`（旧口径，已修正）：
    - `UserMessage.content.length`
    - `AssistantMessage.content + reasoning + toolCalls(name + arguments.toString())`
    - `ToolResultMessage.result.length`（**只数持久化全量字段**）。
  - `BudgetSnapshot.stateChars` 同时写入续段记录 JSON（`AgentContinuationRecordEntity`
    注释“预算快照 JSON 文本”）。
- 既有但未被 G7 复用的压缩器：`domain/workflow/ContextCompactor.kt`（LLM 摘要式，
  依赖 provider/session/persistence/网络，仅在 token 阈值、强制压缩、错误恢复路径调用；
  G7 字符硬停止发生在进入 `runLlmCall` 之前，故不会触发它）。
- 停止码：`domain/audit/StopReason.kt`，原仅有 `BUDGET_EXCEEDED_CODE="BUDGET_EXCEEDED"`
  （时间/token/状态大小/在途副作用共用）。
- 消息模型：`domain/model/AgentMessage.kt`，三个子类是 `AgentMessage` 的**嵌套 data class**；
  `ToolResultMessage` 同时有持久化/UI 全量 `result` 与仅喂模型的 `modelResult`（`null` 时回退 `result`），
  另有 `messageId`（扩展属性 `AgentMessage.id` 对工具结果返回 `messageId`）。
- 持久化：Room 消息实体 `data/local/entity/AgentMessageEntity.kt`
  （含 `isCompactionMarker/isContextSummary` 等列）、`AgentMessageDao`
  （`getMessagesBySessionOnce`、`commitCompaction`）。**本次未改任何实体/DAO/迁移/版本号。**
- 取消/重试：G7 是终态 `break`；本修复不改变用户取消与既有错误恢复动作，仅在“可安全压缩”时
  不进入终态。硬上限错误可由用户导出/备份后新开会话恢复（见 §4）。

## 2. 统计口径核查与修复前后

新增纯函数 `StateBudgetGuard.metrics(messages)`，返回四个独立量：

- `modelFacingChars`：**实际喂模型口径**。工具结果用 `modelResult ?: result`；
  Assistant 补齐 `signature`、`thinkingBlocksJson`（Anthropic 回传必需）与工具调用参数；
- `persistedChars`：UI/Room 全量文本，工具结果始终用 `result`；
- `toolCallArgumentChars`：工具参数占比（便于定位）；
- `messageCount`。

旧 `estimateStateChars` 改为委托 `modelFacingChars`。**两个口径分别计算、绝不相加**，
避免同一工具结果在“喂模型”和“持久化”两个维度被双算。

单测构造值（`StateBudgetGuardTest.metrics_prefersModelResult_andNeverDoubleCounts`，
非线上数字）：

| 构造输入 | 旧口径（只数 `result`） | 新 `modelFacingChars` | 新 `persistedChars` |
|---|---:|---:|---:|
| 1 条工具结果 `result="x"×10000`、`modelResult="y"×100` | 10000 | **100** | 10000 |

- 重复字段/双算核查：`content/reasoning/signature/thinkingBlocks/toolCallArgs/result`
  在单条消息内互不重叠，每个字段只累加一次；`modelFacing` 与 `persisted` 是两种视图，
  不相加。`toolCall.arguments` 用 Kotlin `Map.toString()`（如 `{cmd="ls"}`），
  与真实 JSON 序列化（`{"cmd":"ls"}`，含引号/花括号/转义）不同，因此当前值是**偏保守下界**，
  不含消息 id/role/时间戳等结构开销与 JSON 转义膨胀。精确“序列化后字节/字符”口径
  （`kotlinx.serialization` 编码 + 转义）列为后续增强，本次不谎报为已精确。
- 图片二进制、附件路径不计入字符预算（既有行为，保持）。

## 3. 可恢复本地压缩（新增 `StateBudgetGuard`）

文件：`app/src/main/java/com/aicode/feature/agent/domain/workflow/StateBudgetGuard.kt`

- 触发：仅当 G7 命中**状态字符维度**（`stateChars > 200_000` 且原因含“状态大小”），
  且本轮尚未裁剪、`pendingIrreversible==0`、备份 sink 可用时，在 `Dispatchers.Default`
  同步执行；不依赖网络/LLM，避免“预算已爆还要再调模型摘要”的死锁。
- 保护范围（`computeProtectedFrom`）：最后一条用户消息（当前指令）及其之后的活跃工具单元；
  无用户消息时保护最后一个带工具调用的 Assistant。**当前轮的最新用户指令、在途 toolCall/toolResult
  原样保留**。
- 只做无损结构的文本裁剪，**不增删消息、不改 id/顺序/工具配对、不改 Room schema**：
  - 旧 `ToolResultMessage`：仅改写喂模型的 `modelResult`（若原本为 `null` 则新建），
    持久化/UI 的全量 `result` 不动；
  - 旧 `AssistantMessage`：仅裁剪 `reasoning`；`content`、`toolCalls`、`signature`、
    `thinkingBlocksJson` 原样保留（Anthropic 思考块缺失会导致 400）。
- 裁剪标记为结构化单行，含 `version/kind/originalChars/omittedChars/backupRef`，
  并保留首尾片段（生产默认工具结果头/尾各 4000、思考头 1200/尾 800 字符）。
- 备份（可恢复引用）：
  - 生产 `FileBudgetBackupSink`：`filesDir/agent-budget-backup/<sessionId>/<safeMessageId>.<kind>.txt`，
    并追加 `manifest.jsonl`（messageId/kind/chars/ref）；
  - 测试 `InMemoryBudgetBackupSink`：key→原文 map。
  - **备份失败/返回空时不做任何有损替换**，整体转硬上限（`BACKUP_UNAVAILABLE`），
    已成功落盘的文件仍保留。
- 结果分类：
  - `AlreadyWithin`：未超阈值；
  - `Compacted(messages,before,after,archived)`：裁剪后 `modelFacingChars<=200_000`，
    工作流更新 `state.messages` 并**继续当前轮 LLM 调用**（不 break）；
  - `HardLimit(metrics,reason,archived,backupDir)`：原因机读码
    `NO_COMPRESSIBLE_PAYLOAD` / `ACTIVE_TURN_PROTECTED` / `STILL_OVER_SOFT_LIMIT` /
    `BACKUP_UNAVAILABLE:<detail>`。

## 4. 错误码、恢复行为与在途副作用边界

`StopReason` 新增（`domain/audit/StopReason.kt`）：

- `BUDGET_STATE_HARD_LIMIT`（**终态**）：状态字符超限且本地压缩不可用/不足，
  或备份不可用。错误文案含当前字符数、机器原因、备份目录（或“备份不可用”说明）、
  可操作建议（导出/备份后新开会话、减少超长工具输出），并明确“当前轮已发起的写操作/
  文件修改/推送不会被中断，待其确认后再恢复”。
- `BUDGET_STATE_AUTO_COMPACTED`（**信息性审计码，非终止**）：自动压缩发生时写日志
  （`FileLogger` 标签 `budget_auto_compacted`，含 before/after/archived/backupDir）；
  不设置 `isFinished`、不写终态 stop reason。
- 既有 `BUDGET_EXCEEDED` 保留：运行时长、累计 token、在途不可逆副作用数量超限时仍走原硬停止，
  避免把“在途写操作未确认”误当成可压缩历史。

重试/恢复：本次不新增自动重试按钮；硬上限为终态，续段记录与会话停止原因落
`terminalReasonCode=BUDGET_STATE_HARD_LIMIT`，用户可在导出/备份后新开会话或从备份文件恢复原文。
自动压缩成功时当前轮直接继续，无需用户重试。取消链路未改动。

## 5. Room / 迁移 / 降级

- **未修改** `AgentMessageEntity`、`AgentContinuationRecordEntity`、DAO、数据库版本与迁移。
  不升 `version`，无新增列、无数据迁移 SQL、无降级路径变更。
- 裁剪只改内存中“喂模型”的 `modelResult`（该字段本就是精简/瞬态口径），
  持久化全量 `result` 与既有 `commitCompaction` 机制不受影响；重启后仍从 Room 读全量，
  再次进入预算检查时可重新裁剪并再次归档（幂等：已变短的标记不会被重复当原文归档）。
- 因本 run 为 arm64 定向测试作业（见 §6），**未在该作业内执行全量 Room 迁移/降级测试**；
  本期无 schema 变更，迁移风险与上一版相同。`ci.yml` 全量作业对本 SHA 的终态未在本轮另行确认，
  不谎报为已通过。

## 6. 测试、隔离与 CI 真实结果

新增纯 JVM 测试：
`app/src/test/java/com/aicode/feature/agent/domain/workflow/StateBudgetGuardTest.kt`（8 例，全绿）：

1. `metrics_prefersModelResult_andNeverDoubleCounts`
2. `metrics_countsAnthropicSignatureAndThinkingBlocks`
3. `trim_oldToolResultsAndReasoning_keepsCurrentTurnAndPairing`
4. `trim_whenOnlyProtectedCurrentTurnCompressible_returnsHardLimitAndNoMutation`
5. `trim_whenBackupUnavailable_returnsHardLimitAndDoesNotMutate`
6. `trim_isIdempotent_afterFirstCompact`
7. `computeProtectedFrom_usesLastUserOtherwiseActiveToolUnit`
8. `fileBackupSink_writesRecoverableFileAndManifest`

CI（build-arm64-skimd，debug，`--tests com.aicode.feature.smali*` 与
`--tests ...StateBudgetGuardTest`）：

- 本次实际执行 **105 通过 / 0 失败 / 0 错误**（97 个既有 smali 用例 + 8 个新预算用例）；
  日志中 2 条 “skipped” 是 R8 角色卡步骤的任务级跳过（`仅最终 R8`），**不是 JUnit 用例跳过**。
- 隔离复核（`scripts/ci/quarantine-broken-legacy-tests.sh`，isolate→测后 always restore）：
  - `ToolPermissionPolicyEngineTest.kt` **54 例**，
    SHA-256 `07b1d91b11028bd78ec3fa7b9aedbb232cddd54f878a091628759cf78acf4add`；
  - `StatefulAgentWorkflowTest.kt` **16 例**，
    SHA-256 `48aaf6abfd64b0b1b11412c40a312e758ec97c80a1aa34d94ff496fbdba42516`；
  - 合计 **70 例隔离、不计入通过**；测后 restore 均 `restored+verified`，哈希一致。
- 结论边界：CI success 仅代表 smali 子集 + 预算守卫测试通过；**全量历史测试未执行**，
  被隔离的 2 类 70 例仍因与本期无关的既有编译漂移（已删除的 `RootSettings/RootSettingsRepository`、
  `StreamAccumulator` 构造器）未运行。未删除/篡改任何断言。

## 7. 独立 artifact 核验（Run 53128283315）

产物：`skimd-arm64-debug` → `app-armsolo-debug.apk`，71,478,435 字节（已通过 present_files 交付）。

- SHA-256：`1f621159afde7638052aeb41546a9b66efac14e8f4c70bbd3bb5ef9108f5c573`
- aapt2 badging：`package='com.skimd.debug' versionCode='1705'`，
  versionName `1.7.0-dev+rollback-point-ba950977-52-g1691cf27`，
  `native-code: 'arm64-v8a'`，`targetSdkVersion:'28'`；
  二进制 manifest `uses-sdk minSdkVersion=26 targetSdkVersion=28`。
- zipalign：`zipalign -c -v 4` 通过（4 字节对齐）。
- apksigner：**v2=true**，v1=false、v3/v3.1/v4=false（debug 包为 v2-only，与上一版一致；
  引擎运行时 setV1+setV2 仅 JVM 单测覆盖，未在本机用真机验证 v1）。
- 证书：`CN=AiCode Debug, OU=Custom, O=AiCode, L=Shanghai, ST=Shanghai, C=CN`，
  SHA-256 `df4860e2726fd8b3ec2fd3b4ca287bc7eca64bfd3d4daa5ca5ef794fbe32cca9`
  （与一期/二期同一调试证书）。

### 7.1 文档提交后的最终 HEAD 复跑（代码无变化）

报告提交 `22e0e1f1a8816b272ab44f752ae1d7ab672a649e` 触发 Run
`53131846488`（build-arm64-skimd），结论 **success**（2027-01-01 19:42）。
该提交仅新增本报告，主代码/测试与 `1691cf27` 完全一致。最终产物
`app-armsolo-debug.apk`，71,478,455 字节（已通过 present_files 交付）：

- SHA-256：`a6fac13fb706dc4c417f80001a351574de453ec77ecd02217941464740958c13`
- versionCode `1706`，versionName
  `1.7.0-dev+rollback-point-ba950977-53-g22e0e1f1`，`arm64-v8a`，minSdk 26 / targetSdk 28
- zipalign 4 字节通过；apksigner **v2=true**、v1=false；
  证书 SHA-256 `df4860e2726fd8b3ec2fd3b4ca287bc7eca64bfd3d4daa5ca5ef794fbe32cca9`。

## 8. 未完成项 / 真机与后续边界

- 未做真机验证：SAF 选文件、真实 APK 汇编安装、覆盖安装、资源渲染、v1 签名兼容性、
  预算超限自动压缩后的端到端对话继续与备份文件恢复，均待上机。
- 本次只覆盖“状态字符数”这一可本地压缩维度；时长/token/在途副作用仍硬停止，未做压缩。
- 未接入 LLM 摘要式 `ContextCompactor` 到 G7（避免网络/依赖）；后续可在本地裁剪仍不足时，
  再走既有摘要压缩，并把摘要也写入备份/审计。
- 精确序列化大小（JSON 转义/结构开销）与 Room 冗余列/双算的全量对账未做；当前为保守下界，
  已在 §2 说明公式与采样。
- 自动压缩的 UI 可见提示（事件/横幅）未新增，当前为日志+结构化 marker+备份；
  如需用户可见“已裁剪 N 条、可恢复”，是独立 UI 增量。
- PR 状态：本会话用 `gh` 在当前 fork origin 与上游 `jieapi/AiCode` 均未能解析 PR #2/#3
  （GraphQL `Could not resolve to a PullRequest`），可能已关闭/编号变更或 PR 位于另一未配置远端；
  **未合并、未改 main**。本次仅推送分支与镜像，PR 堆叠/合并准备需在确认正确远端后另行核对。
- 隔离遗留测试的根因修复（`ToolPermissionPolicyEngineTest` 引用已删除 RootSettings；
  `StatefulAgentWorkflowTest` 的 `StreamAccumulator` 构造器漂移）仍未完成，按既有可审计隔离保留。
