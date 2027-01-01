# 二期 AXML 补丁：P0 测试债可追溯隔离、高级能力评估、PR 合并准备与后续路线图

- 分支：`feature/axml-patch-phase2`（不合并 PR、不改 `main`）
- 一期堆叠基线：`feature/smali-apk-export-phase1`（PR #2）
- 本报告对应提交：`8f97a781`（Gradle 源集链调用，脚本编译失败）→ `9c81f0ff`（SourceTask 排除，无效）→ `b3eda1ae`（源集目录级 exclude，仍无效）→ `7c6554d8`（最终：提交的校验和隔离脚本 + workflow/ci.yml 接入，CI 绿）。报告文档提交见文末。
- 范围边界：本文只做 ① 遗留测试隔离的可追溯化、② AXML 高级能力可行性评估（不硬改）、③ PR 合并准备（只准备不合并）、④ 路线图拆分。**不**铺开 AAB/split、native so、IR/CFG、完整方法编辑 UI、revc 二进制集成。

> 诚实性声明：CI 结论以 GitHub Actions 终态为准。本报告区分「通过 / 失败 / 跳过 / 隔离」。
> 本分支 `build-arm64-skimd` 的单测 job 用 `--tests com.aicode.feature.smali*` 只跑 smali 包子集，
> 因此即使该 job 全绿，也**不等于 app/src/test 全量单测通过**；被隔离的两个遗留类不计入通过数。

---

## 1. P0：两个遗留编译阻断测试的可追溯隔离

### 1.1 取证（为什么不是“测试失败”而是“测试编译失败”）

| 测试类 | 静态 `@Test` 数 | 阻断类型 | 根因（已在主源核实） |
|---|---:|---|---|
| `app/src/test/java/com/aicode/feature/agent/domain/permission/ToolPermissionPolicyEngineTest.kt` | 54 | 编译期符号缺失 | 引用的 `RootSettings` / `RootSettingsRepository` 在 `app/src/main` 已不存在（`grep` 主源无命中）。恢复已删除的设置子系统属于产品回滚/重构，与 AXML/smali 补丁无关，成本高、风险外溢。 |
| `app/src/test/java/com/aicode/feature/agent/domain/workflow/StatefulAgentWorkflowTest.kt` | 16 | 编译期构造器漂移 | `StatefulAgentWorkflow.StreamAccumulator` 现构造器为 `(callStartElapsed: Long, responseMessageId: String, materialize: (StringBuilder)->String, emit: suspend(AgentEvent)->Unit, clock: WorkflowClock)`（`StatefulAgentWorkflow.kt:1859`），测试在 382/415/440 行仍按旧参数调用，缺 `emit`/`WorkflowClock`。 |

合计 **70 个 `@Test` 用例被隔离（静态注解计数，非 JUnit 实际执行数）**。它们在当前 `main` 基线上就无法通过 Kotlin 测试编译，与本二期改动无因果关系。

### 1.2 旧做法的问题与新机制

旧 `.github/workflows/build-arm64.yml` 用 `mkdir /tmp/... && mv <两个文件> /tmp/...` 在 runner 上移走源文件：

- 只在 CI 运行时生效，本地/其他 workflow 仍编译失败，排查者看不到原因；
- 移动文件与“删测试”在 diff 层面难以区分，缺乏机器可读的隔离开关与报告；
- `--tests com.aicode.feature.smali*` 是 JUnit 运行期过滤，**无法绕过测试源码集的编译错误**，所以必须在编译输入层处理。

最终机制：**提交的可追溯隔离脚本** `scripts/ci/quarantine-broken-legacy-tests.sh`（替代旧的 runner `/tmp mv`）。

- 仅当 `ISOLATE_BROKEN_LEGACY_TESTS=1` 时执行 `isolate`：把两个文件移动到被 `.gitignore` 忽略的
  `build/ci-quarantine/legacy-tests/`（保留相对目录），并为每个文件写入 `<file>.sha256`；
  测试结束后的 `always()` 步骤执行 `restore`，原样移回并用 SHA-256 校验一致。
- **不删除、不改名、不篡改任何断言**，移动结果不提交；本地默认不隔离（未设环境变量时直接退出），
  开发者仍能看到真实编译债务。
- `build-arm64.yml` 在单测前 isolate、单测后 restore；`ci.yml` 的 universal 全量任务同样接入。
  隔离脚本与 workflow 注释、本报告、`verify-out/axml-patch-phase2.md` 同步写明类名、数量、原因、下一步。
- `ci.yml` 跑的是除这两类外的 universal 全量单测；**其余测试若失败仍会真实标红，不会被本开关掩盖**。

> 真实迭代记录（非测试放水）：
> 1. `android.sourceSets["test"].java.exclude(...)` 链调用在当前 AGP/Kotlin 下脚本编译失败
>    （`Unresolved reference`，候选被解析成 `Configuration.exclude`），run `53116220499`（`8f97a781`）。
> 2. 改 `compile*UnitTestKotlin` 的 `SourceTask.exclude`：脚本可编译，但 KGP 独立计算 Kotlin 源集，
>    任务级 exclude 未过滤 `.kt`，run `53116448505`（`9c81f0ff`）仍报同样未解析符号。
> 3. 改共享 `test` 与所有 `*UnitTest` 源集 java/kotlin 目录级 `configureEach { exclude }`：
>    run `53117565162`（`b3eda1ae`）仍在 `compileArmsoloDebugUnitTestKotlin` 报同样错误，
>    说明本仓库 KGP/AGP 组合下源集 exclude 对这两个文件不生效。
> 4. 最终采用用户允许的“明确隔离任务”：校验和 + 可还原的提交脚本（`7c6554d8`，run `53119215813`，结论见第 7 节）。
>    这是编译期阻断的确定性隔离；根治仍需恢复/重写两个遗留测试（见 1.4）。

### 1.3 测试账目（终态以 GitHub Run 为准）

- 二期 AXML/smali 包子集：上一绿 run `53111920214` 为 **97 tests / 0 failures / 0 errors / 0 skipped**（AXML 新增 36）。
- 隔离方案最终落地 run：`53119215813`（`7c6554d8`），结论见文末「CI 终态回填」。预期 smali 子集仍为 97 且不增减（隔离类本就不在 `com.aicode.feature.smali*` 过滤范围内，此前是因编译失败而整体无法运行）。
- 被隔离：**2 个测试类 / 70 个 `@Test`**（`ToolPermissionPolicyEngineTest` 54、`StatefulAgentWorkflowTest` 16），**未执行、不计通过**。
- 跳过：0（除非 JUnit 自身有 `@Disabled`，本批次未新增）。
- **全量边界**：`build-arm64` job 仍带 `--tests com.aicode.feature.smali*`，只覆盖 smali 包；`ci.yml` 去掉了包过滤、跑 universal 全量（隔离上述两类）。两条流水线都不能表述为“全量历史测试通过”。

### 1.4 遗留债务下一步（不属本二期，需单独立项）

1. `ToolPermissionPolicyEngineTest`：先确认 `RootSettings`/`RootSettingsRepository` 是被有意删除还是迁移/改名。
   - 若功能已移除：删除/归档对应过期测试需产品确认，并在提交说明中给出替代覆盖；
   - 若应保留：恢复主源实现或把测试迁移到新设置域。
2. `StatefulAgentWorkflowTest`：按 `StreamAccumulator` 新构造器（`emit`、`WorkflowClock`）补齐测试夹具；若有状态工作流语义变更，应同步更新断言而非仅凑编译。
3. 修复后删除 `scripts/ci/quarantine-broken-legacy-tests.sh` 及两个 workflow 的 isolate/restore 步骤，并在本报告/一期报告勾选关闭。

---

## 2. AXML 高级能力评估：新增索引/拆分、变长样式 span

结论：**本轮不实现字符串池新增索引/拆分，也不实现变长样式 span 替换**；保留机器可读拒绝码与最小证据，避免损坏资源 ID、字符串池偏移、styles span 偏移与 AXML 合法性。已安全实现的子集如实列出。

### 2.1 已实现的安全增量（不要误报为“高级能力”）

`AxmlBinaryEditor.replaceString`（`app/src/main/java/com/aicode/feature/smali/domain/axml/AxmlBinaryEditor.kt`）：

- 等 UTF-16 码元长度：原地覆盖，pool chunk 大小不变；
- 不等长且**无样式 span**：`AxmlStringPool.rebuild` 重算数据区偏移与 4 字节对齐，styles 原始字节整体搬迁，其后所有 XML chunk 原样跟随，顶层 `RES_XML` size 同步更新（`AxmlBinaryEditor.kt:81-101`）；
- 带样式串仅允许**相同 UTF-16 码元长度**替换（字符位置不变）；长度变化拒绝，reason=`styled_string_length_change`（`AxmlBinaryEditor.kt:38-48`）。

### 2.2 字符串池新增索引 / 共享串拆分

现状：

- 新增字符串属于结构变更。错误文案已声明 `NOT_SUPPORTED` + reason=`add_string_index`（`AxmlErrorCode.kt:62`），但**当前没有请求路径真正抛出该 reason**：新增一个“池中不存在的值”在现有匹配语义下会落到 `NO_MATCH`，而不是“请改用新增索引”。这是一个需要补齐的契约缺口（见下）。
- 共享字符串拆分被显式拒绝：当一个字符串池索引被多个属性/文本引用、用户只想改其中一处时，`AxmlTargetResolver` 给出中文说明“当前字符串池结构不支持拆分为新索引（新增字符串不被允许）”（`AxmlTargetResolver.kt:57-58`）。

可行性评估（为何本轮不硬做）：

- 追加新索引理论上可行：在池尾追加可不动既有索引与 resource map；但必须同时 ① 扩容 offsets 表（`stringCount*4`）、② 重算 `stringsStart`/`stylesStart` 与数据区、③ 正确编码 UTF-16/UTF-8 长度前缀与对齐、④ 把目标属性的 `rawValue` 与（字符串类型的）`typedValue.data` 同时重指向新索引、⑤ 处理去重与“同一值被多处引用”的语义。
- **拆分共享串**风险更高：需要新增索引并改写所有引用点，任一偏移/索引错误都会让整个 AXML 解析失败或资源引用错位；且与“仅替换已有字符串池值、不改资源 ID/节点结构”的验收硬边界冲突。
- 缺少真机/`aapt2` 对“被改坏但能解析”的 manifest 的端到端校验；本地禁止 Gradle，无法快速回归。贸然实现的失败模式是产出非法 AXML 或半写文件，违背“失败不得产出半截 APK”。

最小复现/证据（可在修复时转成单测）：

1. 对真实夹具 `app/src/test/resources/smali/AndroidManifest.xml`（156 串）请求一个池中不存在的全新属性值 → 当前返回 `NO_MATCH`，而非 `add_string_index`。
2. 对被多属性共享的字符串请求单点替换 → 命中 `AxmlTargetResolver.kt:57-58` 的“不支持拆分”说明。
3. 直接调用 `AxmlBinaryEditor.replaceString(doc, index, ...)` 传越界 index → `NO_MATCH`（`AxmlBinaryEditor.kt:24-30`）。

后续方案（独立增量，建议 T 恤：L，约 3–5 人日，估算）：

- 先补契约：在 resolver/engine 增加“意图为新建值/拆分共享串”的显式判定，稳定返回 `NOT_SUPPORTED` + `reason=add_string_index` / `shared_string_split` + 中文建议与 `details{stringIndex,sharedBy,...}`，并加单测锁定；
- 再做**仅池尾追加 + 单属性 rawValue/typedValue 重指**的受控实现，强制“新值不与既有串去重、不拆共享串、不新增 resource map 项”，用 `AxmlDocument.parse` 二次解析 + 全量属性/文本快照对比 + `aapt2` 解析验证；
- 共享串拆分作为更后阶段，需引用点重写与回归，单独验收。

### 2.3 变长样式 span 安全替换

现状：带样式串改变字符数时拒绝，reason=`styled_string_length_change`（`AxmlBinaryEditor.kt:40-48`）。

为何不能简单“搬字节”：

- AXML styles 是按 **UTF-16 码元字符区间**记录的 span（start/end + 名称索引）。文本长度变化后，旧区间语义不再成立；工具无法仅凭旧文本与新文本推断“哪些字符仍应加粗/变色”，这是**语义映射问题**，不是偏移重算问题。
- 即使偏移可整体平移，也需要明确的 span 映射策略（按前缀/后缀对齐、保留公共前缀、或要求调用方提供新 span 表），否则会静默产生错误富文本。

后续方案（T 恤：M，约 2–4 人日，估算）：

- 安全子集：等 UTF-16 码元长度替换（已支持）补显式测试；
- 变长：要求调用方在请求中携带“新文本 + 新 span 区间（或明确的前缀/后缀对齐策略）”，引擎校验 span 不越界、名称索引仍在池内，再重建 styles 段；未提供映射时维持 `styled_string_length_change`。

### 2.4 明确不宣称支持的能力（除非未来真实实现并测试）

新增 resource ID、新增节点/属性/字符串索引、新增资源文件、`resources.arsc` 编辑、主题/资源引用重映射——本轮**均未实现**，遇到时返回 `NOT_SUPPORTED`（或 `UNSUPPORTED_INPUT`）+ 中文建议 + 机器可读 `details`。错误码文案见 `AxmlErrorCode.kt:53-68`。当前 `add_string_index` 仅文案声明、缺请求路径抛出，已在 2.2 登记为待补契约缺口，不谎报完成。

---

## 3. PR 合并准备（只准备，不合并；不改 main）

核查时间：本次会话；`gh` 已登录 `skamidi0`，未回显任何 token。

| PR | 标题 | 状态 | base ← head | 可合并性 | 检查 |
|---|---|---|---|---|---|
| #2 | feat(smali): apk_smali_patch 一期：smali 补丁→对齐重签→导出 | draft OPEN | `restore-dexforge-78d84e22` ← `feature/smali-apk-export-phase1` | `MERGEABLE` / `CLEAN` | 本次查询无阻塞检查结论（以 GitHub 页面为准） |
| #3 | feat(axml): 二进制 AXML 字符串/属性值编辑二期（实验性） | draft OPEN | `feature/smali-apk-export-phase1` ← `feature/axml-patch-phase2`（HEAD `7c6554d8`） | `MERGEABLE` / `CLEAN` | `build` **SUCCESS**（run `53119215813`）；隔离说明见第 1、7 节 |

合并顺序与目标分支：

1. **先合 #2** 到 `restore-dexforge-78d84e22`（若仓库实际默认目标/PR 模板另有规定，以实际为准；当前 #2 目标即该分支）。
2. #2 合入后，#3 的堆叠基线 `feature/smali-apk-export-phase1` 已进入目标分支；将 #3 **改指目标为 `restore-dexforge-78d84e22`**（或当时的实际集成分支），rebase/合并后确认无冲突、CI 全绿、artifact 核验通过，再解除 draft。
3. 禁止合并、禁止改 `main`；一期与二期不混在同一 PR（当前已是两个独立 PR，保持）。

前置条件 / 风险 / 回滚：

- 前置：#3 新 run 全绿（含隔离说明）、artifact 独立核验完成、PR 描述回填测试账目与真机边界；#2 先合且其目标分支 CI 健康。
- 主要风险：#3 堆叠在一期分支上，若 #2 合入方式为 squash 且提交哈希变化，#3 可能需要 rebase；`restore-dexforge-78d84e22` 不含一期基点之后的全部历史，需确认 diff 仅含二期增量。
- 回滚：二期为实验性工具且默认不影响既有打包路径；若合并后出现回归，可 revert #3 合并提交（保留 #2），或在工具层默认关闭 `apk_axml_patch` 入口。

PR 描述/检查清单可在终态确认后更新：测试数与隔离说明、run URL、artifact SHA-256/核验结果、未完成真机边界、“不新增资源/ID/arsc”的能力声明。**本轮未点击合并。**

---

## 4. 后续路线图（拆成独立阶段；估算为 T 恤/人日，仅为量级估计，非承诺）

> 每个 epic 独立可交付、可回滚；未完成项必须留下可编译可测的最小增量或明确边界，不能只写规划冒充完成。

### 4.1 AAB / split APK 合并（T 恤 L，约 5–10 人日）

- 范围：解析 `.aab`（bundle proto/资源表）、按模块/base+feature split 处理；补丁作用于指定 split 条目；重打包为可安装的 split 集合或合并 APK；对齐/签名/导出适配。
- 验收：对真实 AAB 走通 inspect→改值→重编码→条目保序→签名；split 间资源/so 不串扰；安装与覆盖安装在真机验证。
- 依赖：bundletool 或等价纯 JVM 解析（许可证/用途/版本/CI 解析需登记）；现有 ZIP 重打包与 apksig 链路。
- 风险：AAB 不直接可安装、资源表与 proto 复杂、split 签名与对齐规则不同；可能需要新依赖。
- 产物：AAB 补丁引擎、split 清单与导出目录、测试夹具与报告。
- 最小增量：仅“读取并枚举 AAB 条目 + 对单个可改 XML 做最小替换并导出未签名 split 集”，不追求合并成单 APK。
- 禁止：未审计二进制；在未验证安装前宣称“可安装”。

### 4.2 resources.arsc / 新增资源 / 资源引用重映射（T 恤 XL，约 8–15 人日）

- 范围：编辑 `resources.arsc` 字符串池/配置、新增资源条目与 ID、把属性的资源引用（`@id/...`）重映射到新资源；与 AXML 字符串池一致性联动。
- 验收：新增 ID 后 AXML/arsc 索引一致、`aapt2` 可解析、资源解析与渲染正确；引用重映射不破坏既有 ID。
- 依赖：完整 arsc 解析/编码（当前仅 AXML 字符串池）、资源 ID 分配策略、`aapt2` 校验。
- 风险：arsc 是二进制资源表核心，配置/限定符/类型/chunk 偏移联动极强；错误会导致资源丢失或安装失败；与“不改资源 ID”的现边界冲突，需独立设计与评审。
- 产物：arsc 读写器、资源编辑引擎、一致性校验与迁移测试。
- 最小增量：只读枚举 arsc 字符串/配置并输出诊断；或仅对**已存在**的字符串值做等长/安全重建（不新增 ID）。
- 禁止：在没有 arsc 往返与真机渲染验证前宣称支持新增资源/ID/重映射。

### 4.3 native `.so` 补丁（T 恤 L，约 5–10 人日）

- 范围：ELF 解析（节区/符号/重定位）、受控字节补丁或字符串替换、保持对齐与签名；不引入未审计原生工具产物。
- 验收：补丁后 ELF 结构合法、`readelf`/`objdump` 可解析、签名与对齐通过、真机不崩溃。
- 依赖：纯 JVM ELF 库（需许可证审查）或现有已审计工具链；API 26+ 对库对齐/页大小要求。
- 风险：重定位/校验和/签名、多 ABI、W^X/加载器约束（本仓库 proot 场景特殊）。
- 产物：ELF 解析器、安全补丁器、回归测试。
- 最小增量：仅在**已有字符串**上等长替换并校验 ELF 头/节区，不做符号/重定位新增。
- 禁止：打包来源不明的 revc/原生二进制；绕过签名或对齐。

### 4.4 IR / CFG 可视化（T 恤 M–L，约 4–8 人日）

- 范围：smali→中间表示、控制流图/调用图只读渲染，供 Agent 工具 inspect 与人工评审。
- 验收：对样例方法生成可打开的图（节点/边/基本块），与 smali 语义一致；不要求可编辑。
- 依赖：现有 smali 解析；图布局（纯 JVM 或前端，许可证审查）。
- 风险：完整 Dalvik 语义/异常处理/泛型解析复杂；可视化性能。
- 产物：IR/CFG 导出（JSON/DOT/SVG/HTML）与快照测试。
- 最小增量：单方法基本块+跳转边的 DOT/JSON 导出。
- 禁止：在 IR 未稳定前宣称“方法级编辑可安全回写”。

### 4.5 完整 smali/AXML 编辑 UI（T 恤 XL，约 10–20 人日）

- 范围：设置页实验卡片之外的完整表单：节点/属性/文本树、定位选择、diff 预览、校验与冲突提示、撤销/备份、导出与签名状态展示、真机安装引导。
- 验收：桌面/移动端可完成 inspect→改→预览→导出；危险操作二次确认；失败不产生半截包。
- 依赖：现有 Agent 工具契约与引擎、前端状态管理、文件选择（SAF）与真机验证。
- 风险：交互复杂度、真机 SAF/覆盖安装/资源渲染兼容性；当前仅设置页实验卡片。
- 产物：可操作 UI、契约对齐、端到端测试。
- 最小增量：在现有实验卡片上增加“diff 预览 + 明确不支持项灰显/原因”。
- 禁止：把未上机验证的 SAF 选文件、覆盖安装、资源渲染说成已支持。

### 4.6 revc 授权与供应链审计（T 恤 M，约 3–6 人日）

- 范围：仅做授权合规、源码可得性、依赖来源/版本/许可证、漏洞与可复现构建评估；**不直接打包未审计二进制**。
- 验收：形成审计报告（用途、许可证、版本、CI 解析结果、哈希、已知风险、替代方案）；若未来引入，走独立评审与可复现构建。
- 依赖：上游授权文件、源码镜像、依赖锁文件、CI 制品来源。
- 风险：许可证不兼容、闭源/二进制不可复现、供应链投毒；当前仓库已有相关审计草稿（`verify-out/audit-revc-integration-2027-01-01.md`）需复核。
- 产物：合规与供应链评估、准入清单、替代纯 JVM 方案建议。
- 禁止：把未审计 revc 产物接入 APK 打包或作为运行时依赖。

---

## 5. 未完成项与真机验证边界（必须保留）

以下均**未在本轮验证**，不得在 PR/报告中宣称完成：

- 真机 SAF 选文件、真实 APK 汇编后的覆盖安装、升级/回滚与数据兼容；
- 资源渲染正确性（尤其改 `label` 等被 resource map/引用约束的串——本期对引用型属性直接拒绝）；
- v1 签名在高 minSdk 真实设备上的兼容性（Gradle 调试包为 v2-only；运行时引擎默认 `setV1+setV2`，二者差异已在 `axml-patch-phase2.md` 记录）；
- AAB/split、resources.arsc、native so、IR/CFG、完整 UI、revc 二进制集成（见路线图）。

---

## 6. 关键证据与命令

- 仓库：`/home/user/Doubao/chats/38455949757646338/src/aicode-custom`；origin `github.com/skamidi0/AiCode`；分支 `feature/axml-patch-phase2`。
- 隔离取证：
  - `grep -rn "class RootSettings\|interface RootSettings\|RootSettingsRepository" app/src/main/java` → 无命中。
  - `StatefulAgentWorkflow.kt:1859` `StreamAccumulator` 构造器；测试调用 `StatefulAgentWorkflowTest.kt:382/415/440`。
  - 用例计数：`grep -cE "@Test|@org.junit.Test"` 得 54 / 16。
- 机制文件：`scripts/ci/quarantine-broken-legacy-tests.sh`（隔离/还原 + SHA-256）、`.github/workflows/build-arm64.yml`（移除 `/tmp mv`，isolate→test→restore）、`.github/workflows/ci.yml`（universal 全量同样 isolate/restore）。`app/build.gradle.kts` 已回退为不含隔离逻辑（三次 Gradle exclude 尝试均无效，见 1.2）。
- AXML 边界：`AxmlBinaryEditor.kt:38-48`（styled 变长拒绝）、`:81-101`（无样式不等长重建）；`AxmlTargetResolver.kt:57-58`（共享串拆分拒绝）；`AxmlErrorCode.kt:53-68`（机器可读中文建议）。
- PR：`gh pr view 2/3 --repo skamidi0/AiCode`（状态见第 3 节）。
- 凭证：推送前 `gh` 已登录 `skamidi0`；未输出任何 token；如遇 401/403/expired/missing scope 立即停止并报告。
- 本机禁止运行 Gradle；所有构建/测试以 GitHub Actions 为准。

## 7. CI 终态与 artifact 核验（实际结果）

- **最终隔离方案 Run：`53119215813` — success**（job `build` `164490425601`，20m24s；commit `7c6554d8`，分支 `feature/axml-patch-phase2` / 镜像 `custom-axml-patch-phase2`）。
  URL：https://github.com/skamidi0/AiCode/actions/runs/53119215813
- 隔离步骤实际执行（日志原文要点）：
  - `moved .../ToolPermissionPolicyEngineTest.kt -> build/ci-quarantine/...`，sha256 `07b1d91b11028bd78ec3fa7b9aedbb232cddd54f878a091628759cf78acf4add`；
  - `moved .../StatefulAgentWorkflowTest.kt -> build/ci-quarantine/...`，sha256 `48aaf6abfd64b0b1b11412c40a312e758ec97c80a1aa34d94ff496fbdba42516`；
  - 测后 `restore` 两步均 `restored+verified`，哈希与隔离前一致。
- 测试计数（下载 `smali-unit-test-reports` 内 12 个 `TEST-*.xml` 聚合）：
  **tests=97, failures=0, errors=0, skipped=0**。12 个类：AlignedApkPacker 3、ApkInputDetector 7、ApkSmaliPatchTool 11、AxmlDocumentEdit 13、AxmlPatchEngine 11、AxmlPatchTool 7、AxmlStringPool 5、SmaliApkSigner 4、SmaliDexRoundtrip 6、SmaliPatchEngine 7、SmaliPathGuard 11、SmaliTextEditor 12。
- 隔离未执行：**2 类 / 70 个 `@Test`**（54+16），不计通过、不计失败；`build-arm64` 仍带 `--tests com.aicode.feature.smali*`，故本 job 是 smali 包子集；`ci.yml` universal 全量任务已接入同一脚本（其触发与终态以 ci.yml 实际运行为准，本会话未单独等待该 workflow）。

### 7.1 本 Run 产出 APK 独立核验（本机仅下载核验，未跑 Gradle）

- 文件名 / 大小：`app-armsolo-debug.apk`，71,462,999 字节（artifact `skimd-arm64-debug`）。
- SHA-256：`2bf99d59091cb7a1f729614600a0df7b3936eab652ccea6ff7fefbd1c6a98551`。
- `aapt2 dump badging`：
  - `package: name='com.skimd.debug' versionCode='1701' versionName='1.7.0-dev+rollback-point-ba950977-48-g7c6554d8'`
  - `minSdkVersion:'26'`，`targetSdkVersion:'28'`，`native-code: 'arm64-v8a'`，label `SKML`。
- `zipalign -c -p 4`：通过（4 字节对齐 + 页对齐检查无报错）。
- `apksigner verify --verbose`（默认按 minSdk 26 判定）：
  - **v1=false，v2=true，v3=false**；证书 `CN=AiCode Debug, OU=Custom, O=AiCode, L=Shanghai, ST=Shanghai, C=CN`，
    证书 SHA-256 `df4860e2726fd8b3ec2fd3b4ca287bc7eca64bfd3d4daa5ca5ef794fbe32cca9`。
  - 强制 `--min-sdk-version 21` 复核：`ERROR: Missing META-INF/MANIFEST.MF`——即该 **Gradle 调试签名包为 v2-only、无 v1 JAR 签名**，与上一 artifact 结论一致；这不是引擎运行时签名器的行为。引擎 `SmaliApkSigner` 的 `setV1+setV2` 双签路径由 `AxmlPatchEngineTest` 在 JVM 侧覆盖（含强制低平台 v1 断言），但**未在本真机/本 Gradle 包上验证 v1 安装兼容性**。
- 说明：本提交仅改 CI 脚本/workflow 与 Gradle 配置（后又回退），无 app 产品代码变更；versionCode/versionName 因提交数增加而变化，故与上一 artifact 字节不同、大小相同（版本串等长）。

### 7.2 上一已交付产品 artifact（对照）

`df538d49`（run `53111920214`）：`skimd-arm64-debug-gdf538d49.apk`，71,462,999B，SHA-256 `31b4b0024eab9d94e5eedc881bcdfc7a99a48578509d750c465b9dc16e9286de`；详见 `verify-out/axml-patch-phase2.md`。
