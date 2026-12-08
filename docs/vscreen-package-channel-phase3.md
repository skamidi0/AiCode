# Phase 3：虚拟屏安装/卸载通道与 VScreenPackageTool 交付说明

仓库：`src/aicode-custom`（分支 `custom`，HEAD `d0153ef8`）。技术栈：Kotlin + Hilt；minSdk 26 / targetSdk 28 / compileSdk 36；JUnit4 + MockK + Robolectric。本期未执行本地 Gradle 构建，未提交 git、未推送。

## 1. 文件清单

### 1.1 本次新增（backend）

| 文件 | 职责 |
|---|---|
| `app/src/main/java/com/aicode/feature/vscreen/backend/VScreenPackageChannel.kt` | 通道契约：`VScreenPackageBackend`、`VScreenChannelRequest`、`VScreenChannelResult`（Started / Unavailable / Failed）、`VScreenPackageChannel` 接口 |
| `app/src/main/java/com/aicode/feature/vscreen/backend/SystemInstallerChannel.kt` | 系统安装/卸载器 Intent 通道：FileProvider URI、`ActivityOptions.setLaunchDisplayId` 路由副屏、落点 displayId 校验 |
| `app/src/main/java/com/aicode/feature/vscreen/backend/ShizukuShellChannel.kt` | Shizuku Shell 通道：`pm install -r -d --user 0` / `pm uninstall --user 0`；后端未就绪返回 Unavailable |
| `app/src/main/java/com/aicode/feature/vscreen/backend/RootShellChannel.kt` | Root Shell 通道：同一组 `pm` 命令；Root 开关 / uid 0 校验，不可用返回 Unavailable |
| `app/src/main/java/com/aicode/feature/vscreen/backend/ShellCommandBuilder.kt` | 命令内部生成器：结构化字段 → 转义后的 Shell 命令；包名 / 路径白名单校验；模型不接触命令字符串 |
| `app/src/main/java/com/aicode/feature/vscreen/backend/VScreenPackageChannelRouter.kt` | 通道选择与分发：策略偏好解析、AUTO 优先级排序、显式策略不降级、能力不可用上报 |
| `app/src/main/java/com/aicode/feature/vscreen/backend/VScreenPackageTaskStore.kt` | 内存任务状态记录器 + 任务审计条目（`VScreenPackageTask` 状态流转、阶段审计、错误码、时间戳） |
| `app/src/main/java/com/aicode/feature/vscreen/backend/PackageNameValidator.kt` | 包名正则校验 + 保护名单判定复用 |
| `app/src/main/java/com/aicode/feature/vscreen/backend/ApkCacheManager.kt` | APK 来源校验、复制到私有缓存目录、成功/失败后临时文件清理、历史残留清理 |

### 1.2 本次新增（tool）

| 文件 | 职责 |
|---|---|
| `app/src/main/java/com/aicode/feature/vscreen/tool/VScreenPackageTool.kt` | 包管理工具：六个动作、逐次高危审批、保护名单拦截、通道分发、黑白名单维护、任务状态查询 |

### 1.3 本次新增（测试）

| 文件 | 覆盖点 |
|---|---|
| `app/src/test/java/com/aicode/feature/vscreen/backend/ShellCommandBuilderTest.kt` | 命令固定参数、路径/包名注入字符拒绝、合法包名通过 |
| `app/src/test/java/com/aicode/feature/vscreen/backend/PackageNameValidatorTest.kt` | 合法/非法包名、保护名单命中 |
| `app/src/test/java/com/aicode/feature/vscreen/backend/VScreenPackageTaskStoreTest.kt` | 待审批 → 拒绝 / 通过 → 受理 → 成功/失败状态流转；拒绝审计落记录 |
| `app/src/test/java/com/aicode/feature/vscreen/backend/VScreenPackageChannelRouterTest.kt` | AUTO 优先级、AUTO 降级、显式策略不切换通道、全不可用返回 Unavailable（通道全部 MockK，不测真实 Shell） |
| `app/src/test/java/com/aicode/feature/vscreen/tool/VScreenPackageToolTest.kt` | 拒绝 → `USER_REJECTED` 且无命令下发；保护名单拦截；非法包名；审批通过分发；临时文件清理；黑白名单；任务状态查询；能力不可用；安装失败清理 |

> 目录中其余 `InProcess*`、`VScreenControl*`、`VScreenBackend*`、`VScreenAudit` 等文件为并行 Phase 1/2 交付，本阶段未修改。

## 2. 通道策略选择规则

### 2.1 通道分层

1. **系统安装/卸载器（`SYSTEM_INSTALLER`）**：非静默。安装走 `ACTION_VIEW` + APK MIME Type（FileProvider 授权）；卸载走 `ACTION_DELETE` + `package:` URI。`ActivityOptions.makeBasic().setLaunchDisplayId(vscreenDisplayId)` 把界面送到副屏；`vscreenDisplayId < 0` 时返回 `DISPLAY_MISMATCH`，不允许落到主屏。系统弹窗确认仍需用户在副屏完成。
2. **Shizuku Shell（`SHIZUKU_SHELL`）**：`pm install -r -d --user 0 <apkAbsolutePath>`；`pm uninstall --user 0 <packageName>`。Shizuku 非 READY → `CAPABILITY_UNAVAILABLE`，不伪造成功。
3. **Root Shell（`ROOT_SHELL`）**：同一组 `pm` 命令，uid 0。Root 总开关关闭或未拿到 uid 0 → `CAPABILITY_UNAVAILABLE`。

### 2.2 策略解析（`install_strategy`）

| 入参 | 通道候选 |
|---|---|
| `auto`（默认） | Root → Shizuku → 系统安装器，按实时可用性取首个可用；AUTO 下某通道执行失败可继续下一候选 |
| `system` | 仅系统安装器；不可用即 Unavailable，不降级 |
| `shizuku` | 仅 Shizuku Shell；不降级 |
| `root` | 仅 Root Shell；不降级 |

设置页后端偏好（`VScreenBackendPreference`）经 `VScreenPackageChannelRouter.mapPreference` 映射：AUTO→AUTO，SHIZUKU→SHIZUKU，ROOT→ROOT。

### 2.3 命令安全边界

- 模型只提供结构化字段（包名、APK 路径/URI、策略、原因）；命令与 Intent 由通道内部拼装。
- `ShellCommandBuilder` 做包名正则、绝对路径白名单校验与单引号单词级转义；含 `;`、`|`、`&`、`$`、反引号、`..` 等字符的参数直接拒绝（`PACKAGE_INVALID`）。
- Shell 真实执行不在单测范围；测试全部 MockK 通道。

## 3. 审批 / 拒绝 / 审计流程

### 3.1 安装 `install_apk`

1. 解析 `apk_path` / `apk_uri`（二选一）；缺任一 → `PACKAGE_INVALID`。
2. `ApkCacheManager.stage`：校验来源存在、可读，复制到私有 `cacheDir/vscreen_apk_cache`；失败 → `INSTALL_FAILED`。
3. 从归档读取包名 / 版本名（读取失败降级为「未知」，不阻断）。
4. `VScreenPackageTaskStore.createPending`：任务状态 `APPROVAL_REQUIRED`，审计阶段 `REQUESTED`。
5. 构造 `PendingToolPermission`：
   - 摘要：目标包名、版本/APK 来源、执行通道、任务 ID；详情：动作与风险说明。
   - `rememberablePatterns = emptyList()`，`rememberDisabledReason` 标注高危禁止始终允许。
6. `ToolPermissionManager.awaitApproval(request)` 挂起等待：
   - **REJECT**：任务置 `REJECTED`、审计 `REJECTED / USER_REJECTED`；清理缓存 APK；返回 `ToolResult.Error(code="USER_REJECTED")`。不创建安装会话、不写 pm 命令、不拉起安装器。
   - **ONCE / ALWAYS**：一律按本次处理；不写入任何持久化授权（ALWAYS 返回也不记忆）。任务置 `INSTALLING`，进入通道分发。
7. 通道结果映射：
   - `Started`：任务 `INSTALLING`，返回任务快照 + 通道详情；系统安装器缓存 APK 在界面确认前保留，Shell 通道成功后即清理。
   - `Unavailable`：任务 `FAILED / CAPABILITY_UNAVAILABLE`，清理缓存。
   - `Failed`：任务 `FAILED`，通道错误码原样回传，清理缓存。

### 3.2 卸载 `uninstall_package`

1. 包名缺失/正则非法 → `PACKAGE_INVALID`。
2. 保护名单命中（当前应用、启动器、电话/短信、系统框架等）→ `PACKAGE_PROTECTED`，不进入审批。
3. `PackageManager` 查不到目标包 → `PACKAGE_NOT_FOUND`。
4. 创建待审批任务，审批流程同 §3.1；拒绝同样返回 `USER_REJECTED` 且无命令下发。
5. 审批通过后通道分发；Shell / 系统卸载器结果分别映射 `UNINSTALL_FAILED`、`DISPLAY_MISMATCH` 等。

### 3.3 审计记录内容

任务审计条目记录：任务 ID、时间戳、会话 ID、动作（INSTALL_APK / UNINSTALL_PACKAGE）、目标包名、通道、阶段（REQUESTED / REJECTED / STARTED / SUCCEEDED / FAILED）、错误码、非敏感详情。不保存 APK 字节、密码、模型自由文本中的敏感输入。任务日志另在任务记录中保留请求者会话、包名、版本（归档版本名）、来源、通道、结果、时间戳。

### 3.4 临时文件清理

- 拒绝、通道失败、通道不可用：立即清理本次缓存 APK。
- Shell 通道受理成功：命令结束后清理。
- 系统安装器通道 `Started`：缓存文件保留至任务终态（安装器界面仍需读取该文件）；任务记录器与工具内部 `stagedApks` 映射在后续终态回调 / 会话重建时清理（本期骨架；`ApkCacheManager.cleanupStale` 供启动或批量结束后兜底清理历史残留）。

## 4. 动作 × 参数 × 错误码对照表

### 4.1 动作与参数

| 动作 | 必填参数 | 可选参数 | 说明 |
|---|---|---|---|
| `list_packages` | `action` | `third_party_only`（默认 true）、`include_disabled`（默认 false） | 列出已安装应用，含系统/停用过滤、保护与黑名单标记 |
| `install_apk` | `action`，`apk_uri` 或 `apk_path` | `install_strategy`（auto/system/shizuku/root）、`reason` | 高危审批后安装 APK |
| `uninstall_package` | `action`、`package_name` | `install_strategy`、`reason` | 高危审批后卸载应用 |
| `package_task_status` | `action`、`task_id` | — | 查询任务进度 / 结果 |
| `block_package` | `action`、`package_name` | — | 加入黑名单（保护名单拒绝） |
| `allow_package` | `action`、`package_name` | — | 移出黑名单并加入白名单 |

### 4.2 错误码

| 错误码 | 触发场景 | 典型动作 |
|---|---|---|
| `USER_REJECTED` | 用户在审批弹窗选择拒绝；无会话创建、无命令、无安装/卸载器拉起 | install / uninstall |
| `PACKAGE_PROTECTED` | 目标包命中保护名单（系统关键组件、启动器、电话短信、当前应用等） | uninstall / block |
| `PACKAGE_INVALID` | 包名空、格式非法；APK 路径/URI 缺失；命令参数校验失败 | uninstall / block / allow / install |
| `CAPABILITY_UNAVAILABLE` | 所选通道后端未就绪（Shizuku 未授权、Root 未拿到 uid 0、无可用通道） | install / uninstall |
| `INSTALL_FAILED` | APK 不可读/复制缓存失败、安装器拉起失败、Shell 安装退出码非 0、归档解析失败 | install |
| `UNINSTALL_FAILED` | Shell 卸载退出码非 0、卸载器拉起失败 | uninstall |
| `PACKAGE_NOT_FOUND` | `PackageManager` 查询不到目标包；读取应用列表失败 | uninstall / list |
| `TASK_NOT_FOUND` | `package_task_status` 的 `task_id` 无对应任务 | status |
| `DISPLAY_MISMATCH` | 副屏 displayId 未就绪，安装/卸载界面无法路由到副屏（或落点回到主屏，由后续观察层上报） | install / uninstall |

> 未在上述表内的 `UNKNOWN_ACTION` 仅用于工具收到未知 `action` 字符串，不属于包管理业务错误码。

## 5. 状态模型对齐

- 复用 `VScreenPackageTask` / `VScreenPackageTaskStatus`（PENDING、APPROVAL_REQUIRED、INSTALLING、UNINSTALLING、SUCCEEDED、FAILED、REJECTED、CANCELLED）与 `VScreenPackageAction`。
- 任务记录器本期为内存持有；后续落盘只需在 `VScreenPackageTaskStore` 内追加持久化，对外查询接口（`get` / `listAll` / `auditSnapshot`）保持不变。
- `package_task_status` 返回字段：`task_id`、`action`、`package_name`、`package_label`、`source`、`backend`、`status`、`approved`、`reason`、`created_at`、`finished_at`、`error`。

## 6. 待注册接线说明（本期不执行）

1. **不改** `AgentModule.kt`、`ToolRegistry.kt`、AndroidManifest；不引入 MCP / CLI / HTTP / 新依赖。
2. 后续统一装配时，在 `com.aicode.di.AgentModule.provideToolRegistry(...)`：
   - 构造参数追加 `vscreenPackageTool: VScreenPackageTool`；
   - 注册表追加 `register("VScreenPackage", vscreenPackageTool)`（工具内 KDoc 已标注该注释位置）。
3. Hilt 提供 `VScreenPackageChannelRouter` 及其三个通道依赖（`SystemInstallerChannel`、`ShizukuShellChannel`、`RootShellChannel`）；`VScreenPackageTaskStore`、`ApkCacheManager` 标注 `@Singleton` / `@Inject`，可直接由 Hilt 构造。
4. 会话控制器接线时把当前副屏 `displayId` 注入 `VScreenPackageTool.vscreenDisplayId`；未注入前系统安装器通道按 `DISPLAY_MISMATCH` 处理。
5. 后续阶段补充：安装器 / 卸载器结果观察（PackageInstaller 会话状态或命令退出码 + 包名出现/消失轮询），用于把 `Started` 终态收敛到 `SUCCEEDED` / `FAILED`，并在终态清理系统安装器缓存 APK。

## 7. 约束自检

- [x] 安装/卸载逐次经过 `ToolPermissionManager.awaitApproval`；`rememberablePatterns` 置空；ALWAYS 不持久化。
- [x] 拒绝返回 `USER_REJECTED`；拒绝路径无命令、无会话、无安装器拉起；审计仍记录。
- [x] 保护名单拦截；包名正则校验；非法包名拒绝。
- [x] 三通道分层；Shell 后端不可用返回 `CAPABILITY_UNAVAILABLE`；命令内部生成转义。
- [x] APK 存在/可读校验、私有缓存复制、成功/失败清理；审计不含敏感输入。
- [x] 六个动作与参数齐备；任务状态对齐既有模型；后台任务由内存记录器持有。
- [x] 未修改 AgentModule / ToolRegistry / Manifest；未引入 MCP / CLI / HTTP / 新依赖。
- [x] 单测覆盖拒绝、保护名单、非法包名、审批通过分发、临时文件清理、黑白名单、状态流转；不测真实 Shell。
