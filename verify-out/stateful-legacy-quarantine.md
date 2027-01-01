# StatefulAgentWorkflow / ToolPermission 遗留测试修复与隔离收口

- 分支：`feature/axml-patch-phase2`
- 最终代码提交：`95a38faaf9fe5aa6b6307a72b03ce1d2f8e49509`
- 镜像分支：`custom-axml-patch-phase2`（同 SHA 推送）
- 最终 CI：Run **53141711650**（build-arm64-skimd，conclusion=**success**）
- 诊断全量过滤 Run：**53140236038**（175 例：173 通过 / 2 失败，用于定位残留）
- 报告日期：2027-01-01

> 结论先行：**ToolPermissionPolicyEngineTest 54 例已全部修复并进入正常 JUnit 聚合（不再隔离）**；
> StatefulAgentWorkflowTest 16 例中 **14 例修复通过、2 例仍有真实运行时语义失败**，
> 在根因/产品决策完成前**整类保留文件级审计隔离（16 例不计入通过）**。
> 因此最终绿色 Run 是“过滤子集 + 隔离 1 类”的绿，**不等于全量历史测试通过**。

## 1. 提交序列（本批）

| Commit | 内容 |
|---|---|
| `1fa7856c` | ToolPermission 适配 `PhoneControlSettingsRepository`；临时关闭隔离开诊断 CI |
| `96a5a1c2` | 修复 `StreamAccumulator` 三处构造：显式 `emit` + 可控 `WorkflowClock` |
| `00cd7036` | 权限模式类 4 个用例适配 `evaluate` 6 参重载（mode 仍为第 4 参） |
| `95a38faa` | 隔离收口：ToolPermission 移出隔离；Stateful 保留审计隔离；更新脚本/workflow 注释 |

## 2. 测试账目（以 GitHub Actions 聚合 JUnit XML 为准）

### 2.1 最终绿色 Run 53141711650（隔离 Stateful 后，build-arm64 `--tests` 子集）

执行 **159** 例：**159 通过 / 0 失败 / 0 错误 / 0 跳过**。

- `ToolPermissionPolicyEngineTest` **54/54**
- `StateBudgetGuardTest` 8/8
- smali/AXML 系列 97 例（AlignedApkPacker 3、ApkInputDetector 7、ApkSmaliPatchTool 11、
  AxmlDocumentEdit 13、AxmlPatchEngine 11、AxmlPatchTool 7、AxmlStringPool 5、
  SmaliApkSigner 4、SmaliDexRoundtrip 6、SmaliPatchEngine 7、SmaliPathGuard 11、SmaliTextEditor 12）

未在该 job 执行：`StatefulAgentWorkflowTest` 16 例（文件级隔离，见 §4）。
ci.yml 全量 job 同样在 isolate 步骤移动该文件后跑其余全部单测。

### 2.2 诊断 Run 53140236038（关闭隔离、两类都纳入 `--tests`，权威失败分类）

合计 **175** 例：**173 通过 / 2 失败 / 0 错误 / 0 跳过**。

- ToolPermissionPolicyEngineTest：**54/54 通过**
- StatefulAgentWorkflowTest：**14 通过 / 2 失败**

两个残留失败：

1. `toolCallLoopBeyondTurnCapTerminatesWithMaxTurnsReason`
   - 期望停止原因 `MAX_TURNS`，实际 `input_budget_exceeded`。
   - 相关代码：预算边界 `StatefulAgentWorkflow.kt:1365`（`predictedInput >= inputBudget` →
     `AgentAction.LlmError("","input_budget_exceeded")`）先于轮次上限
     `StatefulAgentWorkflow.kt:443`（`nextIterations > MAX_WORKFLOW_TURNS` → `MAX_TURNS_CODE`）触发。
   - 待查：该合成用例仅含少量文本/工具调用，`effectiveInputBudget`（`ModelContextPolicy.kt:34`，
     128k 上下文扣输出预留）理论上约 120k；需追踪 `currentBaselineEstimate/currentBaselineUsage`
     校准（`StatefulAgentWorkflow.kt:1355-1363`）是否把基线用量放大，或确认“预算护栏优先于轮次上限”
     是新的预期产品语义。**未通过改断言把 MAX_TURNS 改成 input_budget_exceeded 来伪装通过。**

2. `toolCycleKeepsStreamAndPersistedIdsAndCreatesNewIdForNextCall`
   - `NoSuchElementException: List is empty`，位置 `StatefulAgentWorkflowTest.kt:250`
     （第二轮 `requests[1]` 中 `filterIsInstance<AgentMessage.AssistantMessage>().single()`）。
   - 待查：首轮工具调用后，工具调用 AssistantMessage 进入下一轮请求的追加/回放时序，
     或 `completeStream` 第二参消息列表的捕获口径；`AgentMessage.AssistantMessage`
     仍承载 `toolCalls`（`AgentMessage.kt:18-34`），并非类型被拆分。
   - 该用例的关键覆盖（stream/persisted id 延续、新调用新 id、reasoning 回传）予以保留，
     未删除、未弱化。

## 3. 已修复的契约漂移（非生产安全语义变更）

### 3.1 ToolPermission：RootSettings → PhoneControlSettings

- 旧测试 mock 已删除的 `com.aicode.feature.root.domain.RootSettingsRepository` 并调用
  `root.current()`；生产引擎构造器第三参现为 `PhoneControlSettingsRepository`，
  手机控制分支调用 `currentSettings()`（suspend）。
- 改为 `coEvery { phone.currentSettings() } returns PhoneControlSettings()`（默认
  `confirmMode=ASK`、`enabled=false` 等），保留“走正常评估分支”的原始意图。
- 54 条权限裁决断言（含 AUTO 放行、PLAN 危险工具拒绝、记忆规则、提权等）**一字未删、未弱化**。

### 3.2 StreamAccumulator：构造参数顺序

- 当前签名
  `(callStartElapsed, responseMessageId, materialize, emit, clock = SystemDefault)`。
  Kotlin 尾 lambda 绑定到**末位 `clock`**，导致旧写法 `materialize={...} ) { events.add(it) }`
  报：缺 `emit`、`Function0<Boolean>` 与 `WorkflowClock` 不匹配、`materialize` 内 `it` 无法推断。
- 修复：显式传 `emit = { events.add(it) }`；注入读取可变 `now` 的可控
  `WorkflowClock`（`nowMs/elapsedRealtimeMs` 均返回 `now`），替代仅对
  `SystemClock.elapsedRealtime()` 生效的静态桩。60ms 节流窗口、文本/思考顺序、
  重试/换 key 丢弃脏缓冲等断言全部保留（这 3 个用例已通过）。

### 3.3 权限模式同步/委托：evaluate 重载

- 工作流 `requestPermission` 实际调用 6 参重载
  `evaluate(tool, toolName, args, mode, project, taskKey)`
  （`StatefulAgentWorkflow.kt:2543`；源码第 7 项为 suspend continuation）。
- 旧测试桩/校验只匹配 4 参重载 `(tool,name,args,mode)`，导致 `capture(evaluatedModes)`
  为空（`expected:<[AUTO]> but was:<[]>`），委托写用例的 `executeDelegatedTool` 也因
  真实重载未桩而未走到。
- 修复：4 处改为匹配 6 参重载，**mode 仍捕获第 4 参**，`project/taskKey` 用 `any()`；
  委托最终参数、本地执行 0 次、checkpoint 0 次、模式同步/PLAN 回滚等关键断言保留。
  修复后 `exitingPlan...`、`pendingManual...`、`rejectedPlanExit...`、
  `delegatedWrite...` 4 例均通过。

## 4. 隔离机制（可审计，保留为应急脚本）

- 脚本：`scripts/ci/quarantine-broken-legacy-tests.sh`（isolate/restore，SHA-256 记录与还原校验，
  `build/ci-quarantine/` 已被 gitignore，不提交移动结果）。
- 当前 `FILES` **仅** `StatefulAgentWorkflowTest.kt`（16 例）；ToolPermission 已移出。
- 接入点：`.github/workflows/build-arm64.yml`（`ISOLATE_BROKEN_LEGACY_TESTS=1`，
  isolate 在单测前、restore `if: always()`）与 `.github/workflows/ci.yml`（全量单测前 isolate、
  测后 restore）。
- 脚本头注释与两个 workflow 注释已更新：明确这是**运行时失败隔离（非编译阻断）**、
  14 例已修、2 例残留；脚本“仅应急/审计，不代表常规测试入口”。
- 本地默认不隔离（未设 `ISOLATE_BROKEN_LEGACY_TESTS=1` 时 isolate 直接退出）。
- 恢复条件：2 个残留用例修复并在正常聚合通过，或经业务确认更新契约后，
  删除 `StatefulAgentWorkflowTest.kt` 隔离项与两个 workflow 的 isolate/restore 接入
  （脚本可保留为默认不启用的应急工具，但需注明无 workflow 引用）。
- 更精细的替代（后续可选）：在 ci.yml 用 JUnit `--tests` 精确排除这 2 例，
  让其余 14 例在全量 job 中也运行；当前为与既有审计机制一致采用整类移动。

## 5. 独立 APK 核验（Run 53141711650，artifact `skimd-arm64-debug`）

- 文件：`app-armsolo-debug.apk`，大小 **71,478,435 B**
- SHA-256：`e9e0d5c575e226dc7e2f8917af78b049eb6083adaccddaf45076b5bb6354cd66`
- aapt2 badging：包名 `com.skimd.debug`，versionCode **1711**，
  versionName `1.7.0-dev+rollback-point-ba950977-58-g95a38faa`，
  minSdk **26**，targetSdk **28**，ABI `arm64-v8a`
- zipalign：`Verification succesful`（exit 0）
- apksigner：v1=**false**，v2=**true**，v3=false；
  证书 SHA-256 `df4860e2726fd8b3ec2fd3b4ca287bc7eca64bfd3d4daa5ca5ef794fbe32cca9`
  （CN=AiCode Debug，与既有 debug 证书一致）
- 说明：本批仅改测试与 CI 脚本，APK 与上一已核验包同为 debug 签名链路；
  未做真机安装/运行验证。

## 6. PR / Remote 状态（只读，未合并、未改 main）

- origin `https://github.com/skamidi0/AiCode.git`；upstream `https://github.com/jieapi/AiCode.git`；
  分支 upstream=`origin/feature/axml-patch-phase2`；gh 已登录 `skamidi0`。
- PR **#3**（OPEN/DRAFT）：`feature/axml-patch-phase2` @ `95a38faa` → base
  `feature/smali-apk-export-phase1`；`mergeable=true`（最终绿后 mergeState 以 GitHub 实时为准）。
- PR **#2**（OPEN/DRAFT）：`feature/smali-apk-export-phase1` @
  `63c28870e137794160025dfd49cedf89db2559f3` → base `restore-dexforge-78d84e22`
  （非 main；合并 #2 前需确认该 base 已合入 main 或决定 retarget 到 main）。
- 未执行任何合并、未改 main。

## 7. 未完成 / 需决策

1. 两个残留 Stateful 用例（§2.2）：需判定是**生产缺陷（预算护栏/基线校准、工具消息回放）**
   还是**测试契约过时**；建议后续独立提交，修复后取消整类隔离并删除 workflow 接入。
2. PR #2 base `restore-dexforge-78d84e22` 的合入/retarget 策略；#2 合入后 #3 的 base 应指回 `main`
   或新的集成分支（合并顺序、回滚方案见 `verify-out/phase2-p0-and-roadmap.md`）。
3. 压缩过程的用户可见提示（“正在压缩历史上下文并备份/完成字符数与备份位置”）未在本批实现，
   留作独立 UI 增量；不影响当前测试与打包。
4. 真机安装、v1 签名（当前仅 v2）、完整 smali/AXML 交互与资源引用重映射等边界仍未覆盖。
