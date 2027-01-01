# Smali 文本补丁 → 重打包 → 对齐 → 签名 → 导出 一期最小闭环

- 分支：`feature/smali-apk-export-phase1`（从 `92ce9b8d7dd144f42ce45f5bbf7907b7316fc6a3` 切出）
- 状态：**纯代码实现 + 本地 JVM 单测编写完成；未本地构建、未跑 Gradle、未执行任何二进制、未 push**。编译/测试结果**待 GitHub Actions（`:app:assembleUniversalDebug`、`:app:testUniversalDebugUnitTest`）验证**，本文不编造通过结果。
- 边界：未新增/修改 Room 表、迁移、versionCode 逻辑（下限仍 1690）；未触发 R8；默认 Debug 变体；未改首轮 `audit-revc-integration-2027-01-01.md` 结论。

---

## 1. 一期做了什么

Agent 结构化工具 `apk_smali_patch` 支持 `inspect` / `patch` 两个动作，跑通：

1. 输入解析：`content://`（SAF/文件选择器，经 `PickedUriReader`）或应用工作区/私有目录内路径（经 `WorkspacePathMapper` 逐段解析符号链接）；复制到私有工作目录并流式计算 SHA-256。
2. 输入检测：非 ZIP/损坏、空文件、AAB（`.aab`、`base/manifest/`、`BundleConfig.pb`）、compact dex（`cdex` 魔数 / `.cdex` 条目）、split（二进制 `AndroidManifest.xml` 中 `com.android.vending.splits` 等标记）分别拒绝。
3. 定位：多 dex 自动找到类所在的 `classesN.dex`；`className`（`com.foo.Bar` 或 `Lcom/foo/Bar;`）与 `smaliPath` 二选一；`inspect` 分页（稳定排序）列方法并可返回目标方法 smali 片段。
4. 修改（互斥两模式）：
   - 文本替换：`oldText` 必须唯一精确匹配；0 次 `NO_MATCH`、多处 `AMBIGUOUS_MATCH`（错误信息带匹配次数与类名）。
   - 方法替换：按 `methodName`（+可选 `methodSignature`）整体替换；不存在 `METHOD_NOT_FOUND`、重载歧义 `AMBIGUOUS_METHOD`。
5. 汇编/校验：baksmali 反汇编目标 dex（仅该 dex 回写），smali 2.5.2 汇编；语法错误归类 `BAD_SMALI`，其余汇编失败 `ASSEMBLE_FAILED`；dexlib2 重新解析 + 手工 Adler32/SHA-1 头校验（`DEX_VERIFY_FAILED`）。失败清理本次 `work/`，**不产出半截 APK**。
6. 重打包：保序、保原始压缩方式（STORED/DEFLATED）复制全部条目，仅替换目标 `classesN.dex`；删除旧 v1 签名条目（`META-INF/*.SF/.RSA/.DSA/.EC`）并把 `MANIFEST.MF` 裁剪为仅主属性段。
7. 对齐：纯 JVM 计数输出流 + ZIP extra TLV（id `0xCAFE`）实现 STORED 数据偏移 4 字节对齐，对齐发生在签名前；`ZipAlignmentInspector` 解析中央目录自检。不依赖本机 zipalign。
8. 签名：复用 `SelfSignedCert.ensure(filesDir)` 的本机 RSA 密钥与 apksig 链路，v1+v2（minSdk 24，与 `ApkInjector` 一致；v3 未强制）；签名后 `ApkVerifier` 自检，失败 `SIGN_VERIFY_FAILED`。
9. 备份/导出/清理：原 APK 备份到 `filesDir/smali-patch/<sha256>/<时间戳>/original.apk`；产物默认 `<原名去扩展名>-patched-debug.apk`，重名追加 ` (2)`/` (3)`；API29+ 导出 MediaStore Downloads（`Download/AiCodeSmaliPatch`），低版本写外部 Downloads 并经 FileProvider 分享；返回绝对路径、content uri、大小、SHA-256。导出失败降级为成功+warning（内部签名产物仍可用 FileProvider 分享）。
10. 取消/超时：默认 120s（上限 300s），`withTimeoutOrNull` 超时返回 `TIMEOUT`；父协程取消以 `CancellationException` 传播，工具边界映射为 `CANCELLED`；失败/取消清理 `work/`，保留 `original.apk`。提供按 hash 清理与 7 天 LRU 清理接口。
11. 权限/台账：patch 能力 `WRITE_WORKSPACE + MODIFY_APK`，`MODIFY_APK` 进入「不可记忆」单次确认（`NON_REMEMBERABLE_CAPABILITIES`）；inspect 仅 `READ_WORKSPACE`。副作用台账把 `MODIFY_APK` 计入写能力，工具名含 `patch` 判为不可逆；业务失败以 `ToolResult.Error(code)` 返回，不会被记为成功重放。
12. 发现入口：设置→脱壳/解包页新增静态「Smali 补丁（实验性）」卡片（能力/不支持输入/复制示例指令/产物目录）；工具已注册进 `ToolRegistry`、`ToolCatalogMetadata` 与目录一致性测试。

> 说明：一期**未做**完整 smali 编辑器 UI；Agent 工具目录、会话调用与设置页说明卡片即为用户可发现入口。

---

## 2. 选型、依赖与许可

### 2.1 坐标

`app/build.gradle.kts`（现有 `org.smali:dexlib2:2.5.2`、`com.android.tools.build:apksig:8.2.2` 附近）新增：

```kotlin
implementation("org.smali:baksmali:2.5.2")
implementation("org.smali:smali:2.5.2")
```

- 许可：Apache-2.0（org.smali 2.5.2 与现有 dexlib2 同栈）。
- 选择理由：与项目已固定的 `dexlib2:2.5.2` 完全同版本，`Smali`/`Baksmali`/`DexFileFactory` API 已用 JDK17 `javap` 静态核验；不引入新的 dexlib2 大版本，降低与现有 APK 注入链路（ApkInjector）共存风险。
- **未验证项（需 CI 确认）**：2.5.2 的传递依赖（guava、commons-* 等）与当前 Gradle 8.14 / Kotlin / 现有依赖解析是否冲突；Kotlin 元数据与当前编译器是否兼容。本地禁止构建，无法给出解析结果。若 CI 报依赖冲突或元数据错误，按第 6 节预案处理，**不要为升级而升级其他库**。

### 2.2 备选方案评估

- **`com.android.tools.smali:smali/baksmali:3.x`（维护中）**：需要配套 `dexlib2:3.x`，包名由 `org.jf.*` 迁移到 `com.android.tools.smali.*`，API 与异常体系有变更；与现有 `dexlib2:2.5.2`、`ApkInjector` 共存可能产生重复类/版本错位。除非 CI 证明 2.5.2 在当前工具链确实无法解析/编译，否则一期不引入。
- **容器 CLI 兜底（`ReverseToolsInstaller` 式钉版本 + SHA-256 + 自检 + 原子替换）**：仅在 JVM 库方案被 CI 证伪时启用。领域层已通过 `SmaliPatcher` 接口与 Android 服务隔离，可在不改动工具契约/权限/台账的前提下新增 `ContainerSmaliBackend`（下载/执行钉版本 baksmali/smali 二进制）。**本轮未下载、未执行任何二进制**（含 `/tmp/revc-upload-inspect`）。

### 2.3 运行时兼容性

JVM 单测只覆盖汇编/打包/对齐/签名/输入检测/编排逻辑。真实 Android 设备上的：dex 版本（035–041+）反汇编/汇编正确性、apksig v1/v2 在各 Android 版本的安装兼容性、MediaStore/FileProvider 导出与分享、SAF content uri 授权，均需真机/CI 验证（见第 7 节）。

---

## 3. 新增 / 修改文件

### 3.1 修改（8 个）

| 文件（绝对路径） | 职责 |
|---|---|
| `app/build.gradle.kts` | 新增 baksmali/smali 2.5.2 依赖。 |
| `app/src/main/java/com/aicode/di/AgentModule.kt` | 注入 `ApkSmaliPatchTool` 并在 `ToolRegistry` 注册 `apk_smali_patch`。 |
| `app/src/main/java/com/aicode/feature/agent/domain/tool/AgentTool.kt` | 新增 `ToolCapability.MODIFY_APK`。 |
| `app/src/main/java/com/aicode/feature/agent/domain/permission/ToolPermissionPolicyEngine.kt` | `MODIFY_APK` 加入不可记忆集合；generic 分支给专属单次确认原因。 |
| `app/src/main/java/com/aicode/feature/agent/domain/audit/SideEffectSupport.kt` | `MODIFY_APK` 计入写能力；资源键增加 `apk`。 |
| `app/src/main/java/com/aicode/feature/agent/domain/tool/ToolCatalogMetadata.kt` | 新增 `apk_smali_patch` 目录元数据（group `reverse-patching`）。 |
| `app/src/main/java/com/aicode/feature/settings/presentation/component/UnpackSection.kt` | 在脱壳页插入 `SmaliPatchInfoCard()`。 |
| `app/src/test/java/com/aicode/feature/agent/domain/tool/ToolCatalogMetadataContractTest.kt` | 契约期望列表加入 `apk_smali_patch`（15→16）。 |

### 3.2 新增 main（15 个）

包根 `com.aicode.feature.smali`：

| 文件 | 职责 |
|---|---|
| `domain/SmaliPatchTypes.kt` | 22+1 个错误码、`SmaliPatchException`、请求/方法/inspect/结果模型与稳定 JSON 序列化。 |
| `domain/SmaliPathGuard.kt` | 目录包含校验、smali 相对路径校验、输出文件名清洗/重名追加、默认名。 |
| `domain/SmaliTypeNames.kt` | 类名↔type 描述符↔smali 路径归一化。 |
| `domain/ApkInputDetector.kt` | ZIP/AAB/cdex/split/损坏/无 dex 静态检测。 |
| `domain/SmaliTextEditor.kt` | 字面量计数、唯一替换、方法块解析/选择/整体替换、签名归一化。 |
| `domain/SmaliDexRoundtrip.kt` | dex 自然排序/定位、方法分页、baksmali 反汇编、smali 汇编、dexlib2+校验和验证、API 推断。 |
| `domain/AlignedApkPacker.kt` | 保序保压缩方式重打包、删旧签名、MANIFEST 裁剪、STORED 4 字节对齐（TLV）、中央目录自检。 |
| `domain/SmaliApkSigner.kt` | apksig v1+v2 签名与 `ApkVerifier` 自检。 |
| `domain/SmaliServices.kt` | `SmaliPatcher`/`SmaliInputResolver`/`SmaliKeyProvider`/`SmaliPackageInfoReader`/`SmaliExporter`/`SmaliArtifactCleaner` 隔离接口。 |
| `domain/SmaliArtifactStore.kt` | 按 `<sha>/<时间戳>/` 的备份/work/out 布局、重名时间戳、按 hash 清理与 7 天 LRU。 |
| `domain/SmaliPatchEngine.kt` | 端到端编排：校验→复制算 hash→检测→包信息→抽 dex→定位→inspect/patch→汇编校验→对齐打包→签名验签→导出→清理；超时/取消/错误映射。 |
| `data/AndroidSmaliServices.kt` | content/本地路径解析与越权拒绝、本机密钥、PackageManager 包信息、MediaStore/FileProvider 导出、清理。 |
| `di/SmaliModule.kt` | Hilt 绑定与引擎 Provider。 |
| `presentation/SmaliPatchInfoCard.kt` | 设置页静态能力说明卡片与示例指令复制。 |
| `feature/agent/domain/tool/smali/ApkSmaliPatchTool.kt` | Agent 工具参数 schema、能力/权限、JSON 契约、错误码透传、取消映射。 |

### 3.3 新增测试（9 个，其中 8 个测试类共 61 个 `@Test`，1 个夹具）

目录 `app/src/test/java/com/aicode/feature/smali/`：

| 文件 | 用例数 | 覆盖 |
|---|---:|---|
| `SmaliTextEditorTest.kt` | 12 | 计数、唯一替换、0/多匹配、方法替换/签名歧义/不存在、方法头解析。 |
| `SmaliPathGuardTest.kt` | 11 | `..`/绝对路径/符号链接逃逸、smali 路径、输出名分隔符、重名 `(2)(3)`、默认名。 |
| `SmaliDexRoundtripTest.kt` | 6 | 定位/分页、反汇编→修改→汇编→校验、非法语法分类、损坏校验和。 |
| `AlignedApkPackerTest.kt` | 3 | STORED 4 字节对齐、ZIP 完整、签名条目删除、MANIFEST 裁剪、其余条目字节不变、签名判定。 |
| `SmaliApkSignerTest.kt` | 4 | RSA 签名+ApkVerifier 通过、篡改后失败、空证书链 `SIGN_FAILED`。 |
| `ApkInputDetectorTest.kt` | 7 | 合法 dex、不存在/空/非 ZIP、AAB、cdex、split。 |
| `SmaliPatchEngineTest.kt` | 7 | 文本替换成功+hash+changedFiles+指令变化、方法替换+导出 uri、多 dex 仅目标变、非法 smali 无产物且备份保留、超时、协作取消传播、包信息缺失 warning。 |
| `ApkSmaliPatchToolTest.kt` | 11 | 参数校验、className/smaliPath 互斥、权限拒绝透传、NO_MATCH、成功 JSON 契约、inspect 分页、能力与元数据、CANCELLED/TIMEOUT 映射、patcher 异常透传。 |
| `SmaliTestFixtures.kt` | — | 用 smali 库构造最小 dex、拼 APK（含旧签名条目/STORED）、AAB/cdex 夹具、RSA 密钥。 |

> 测试均为纯 JVM（JUnit4 + MockK + kotlinx-coroutines-test；未依赖 Robolectric）。**用例为本地编写数量，尚未执行，结果待 CI。**

---

## 4. 稳定 JSON 契约

成功（`ToolResult.Success.data`）与失败（`ToolResult.Error`）均遵守：

```json
{
  "ok": true,
  "status": "success",
  "action": "patch",
  "outputApk": "/abs/path/patched-debug.apk",
  "outputUri": "content://... 或 null",
  "sha256": "hex 或 null",
  "packageName": "com.example.app 或 null",
  "versionName": "1.0 或 null",
  "changedFiles": ["classes.dex"],
  "warnings": [],
  "errorCode": null,
  "message": "...",
  "data": { }
}
```

- `status`：`success` / `failed` / `partial` / `cancelled`。
- `inspect` 时 `data` 含 `dex/className/smaliPath/total/limit/offset/methods[{name,signature,returnType,parameters,smali}]/snippet/snippetMethod/snippetSignature`。
- 失败时 `ok=false`、`outputApk/outputUri/sha256=null`（导出降级场景除外：签名产物仍在应用内，warning 说明导出失败），**绝不伪造成功产物**。
- 工具层业务失败返回 `ToolResult.Error(message, code)`，工作流据此记失败而非成功重放。

### 4.1 错误码

`APK_NOT_FOUND`、`UNSUPPORTED_INPUT`、`APK_READ_FAILED`、`CLASS_NOT_FOUND`、`METHOD_NOT_FOUND`、`NO_MATCH`、`AMBIGUOUS_MATCH`、`AMBIGUOUS_METHOD`、`BAD_SMALI`、`ASSEMBLE_FAILED`、`DEX_VERIFY_FAILED`、`REPACK_FAILED`、`SIGN_FAILED`、`SIGN_VERIFY_FAILED`、`ALIGN_FAILED`、`EXPORT_FAILED`、`PATH_ESCAPE`、`URI_FORBIDDEN`、`CANCELLED`、`TIMEOUT`、`PERMISSION_DENIED`、`INTERNAL_ERROR`，另加参数级 `BAD_ARGS`。每个码在 `SmaliErrorCode.suggestion()` 有中文建议。

---

## 5. 使用示例

Agent 指令（工具名精确为 `apk_smali_patch`）：

```text
用 apk_smali_patch 把 <apk路径或content://> 中 Lcom/foo/Bar; 的 onButtonClick 方法体替换为：
先调用 super.onButtonClick(view) 并在点击时打印一行日志；
如果 oldText 不唯一或方法有多个重载，请先用 inspect 列出方法签名再重试，最后导出 patched APK。
```

结构化调用（参数为 JSON，不做 shell 拼接）：

```json
{
  "action": "patch",
  "apk": "content://... 或工作区内 base.apk",
  "className": "Lcom/foo/Bar;",
  "methodName": "onButtonClick",
  "methodSignature": "(Landroid/view/View;)V",
  "newText": ".method public onButtonClick(Landroid/view/View;)V\n    .registers 2\n    return-void\n.end method",
  "outputName": "my-patched",
  "timeoutMs": 120000
}
```

inspect：

```json
{ "action": "inspect", "apk": "...", "smaliPath": "com/foo/Bar.smali", "limit": 50, "offset": 0 }
```

产物目录：`filesDir/smali-patch/<输入SHA-256>/<时间戳>/original.apk`（备份）、`work/`（临时，成功后清理）、`out/<名>-patched-debug.apk`。

---

## 6. 已知限制与后续

1. **未真机/未 CI 验证（最高优先级）**：2.5.2 依赖解析与 Kotlin 元数据、smali/baksmali 对真实 APK dex 版本的反汇编/汇编、apksig v1+v2 在目标 Android 版本的安装与覆盖升级、MediaStore/FileProvider 导出分享、SAF 授权。**待 GitHub Actions 与真机验证。**
2. **签名身份**：复用每设备本机 `inject_key.p12`（与日志猎手注入同一身份），便于覆盖升级；不同设备签名不同、互不信任。v3 签名未强制，如目标要求可在 `SmaliApkSigner` 打开。
3. **不支持输入**：AAB、split 合并、native/.so patch、resources.arsc/AXML 编辑、Flutter/IL2CPP、IR/CFG 可视化——均返回 `UNSUPPORTED_INPUT` 与建议，不伪成功。
4. **完整编辑器 UI 未做**：当前为设置页静态卡片 + 复制示例；后续可做方法列表/片段编辑/差异预览。
5. **容器 CLI 后端**：若 JVM 库在 CI 不可用，按 `SmaliPatcher` 接口新增钉版本+SHA-256+自检的容器实现（参考 `feature/reverse/ReverseToolsInstaller.kt`），本轮不下载二进制。
6. **导出失败降级**：公共目录导出失败不破坏已签名产物，可经 FileProvider 分享；后续可补显式“重试导出/分享”动作。
7. **取消粒度**：超时为协程级；阻塞式大文件 IO 的中断响应取决于底层是否响应中断，超大 APK 可能存在收尾延迟。
8. 未改 Room/迁移/versionCode/AgentDatabase；若后续要持久化补丁任务/产物元数据，需另走数据库变更评审（本轮刻意不做）。

---

## 7. CI / 真机待验证清单

- [ ] `:app:assembleUniversalDebug` 编译通过（重点：smali/baksmali 2.5.2 传递依赖、Hilt 绑定、Kotlin 元数据）。
- [ ] `:app:testUniversalDebugUnitTest` 全部通过（61 个用例；含 `ToolCatalogMetadataContractTest` 16 项一致性）。
- [ ] 真机：选择 SAF content uri 与工作区路径各一次；多 dex 仅目标变化；重名 `(2)`；备份保留。
- [ ] 真机：导出 Downloads 与低版本 FileProvider 分享；安装签名产物并验证 v1/v2。
- [ ] 真机：AAB/split/cdex 输入返回明确错误且无产物。
- [ ] 真机：patch 权限弹窗为单次确认、不可记忆；inspect 不弹窗（只读）。

> 本文所有“通过/失败”结论在 CI 与真机执行前均为占位；未在本地执行任何构建或测试命令。

---

## 8. 推送与 CI 状态（organizer 回填，2027-01-01）

### 8.1 已完成的远端动作

- 分支：`feature/smali-apk-export-phase1`（从 `92ce9b8d7dd144f42ce45f5bbf7907b7316fc6a3` 切出），提交 `09d4f30d37e8e8f3aceec9e5d310e68344dd32d4`，已 push 并设置 upstream。
- Draft PR：<https://github.com/skamidi0/AiCode/pull/2>（已用 REST 把 base 从 `main` 改为实际集成基线 `restore-dexforge-78d84e22`；**未合并、未请求评审**）。
- 临时触发分支 `custom-smali-apk-export-phase1`（用于尝试触发 `build-arm64.yml` 的 `custom-*` push 规则）在确认不触发后已删除。
- 推送凭证有效：`git push` 成功（未在任何输出中回显凭证）。

### 8.2 CI 阻断（需要仓库管理员处理，非代码问题）

现象（2027-01-01 00:2x–00:3x CST 多次复测）：

1. `gh workflow run build-arm64.yml --ref feature/...` 与 REST dispatch 均返回
   `422 Actions has been disabled for this repository.`
2. push 到 `custom-*` 分支后，按 commit SHA 查询 `actions/runs` 为 **0**；PR #2 无 checks。
3. 但 `GET /repos/skamidi0/AiCode/actions/permissions` 返回 `enabled=true, allowed_actions=all`，各 workflow `state=active`；最近一次成功运行停在 2026-12-29（`Sync ...` 定时任务）。
4. 当前 gh 经典 token 的 OAuth scopes 为：`admin:repo_hook, audit_log, delete:packages, repo, workflow, write:packages`；**缺少 `actions:write`（手动 dispatch 所需）与 `read:org`（gh pr 编辑/GraphQL 所需）**。

判断：仓库 Actions 实际执行被禁用（设置页 Actions 开关）或 token 缺少 actions 写权限，二者都需管理员在 GitHub 侧确认/恢复；在恢复前无法取得 CI 结果与 arm64 artifact，**未编造任何测试通过或 APK 哈希**。

恢复后 organizer 将自动/手动继续：

- 全量单测与 universal 编译：因 `ci.yml` 仅在 push `main` 或 **PR→main** 时触发，对 `restore-*` 基线的 PR 不触发；可选方案：① 给 `ci.yml` 增加 `workflow_dispatch`（小改动，推荐，便于反复验证）；② 临时推 `custom-*` 分支跑 `build-arm64.yml`（armsolo debug 编译 + 仅 CharacterCardCodecTest）；③ 开 PR 到 `main` 触发完整 `testUniversalDebugUnitTest`（diff 会包含 restore 基线历史提交）。
- arm64 Debug 产物独立复核（用户要求）：下载 `skimd-arm64-debug` artifact，用 `aapt2 dump badging` 核对包名/versionCode（≥1690 口径）/ABI，用 `apksigner verify --verbose --print-certs` 核对 v1/v2 与签名证书，`sha256sum` 留痕；产物路径、哈希、CDN 下载信息回填本文件第 9 节。
- 若 CI 暴露编译/测试失败：在本特性分支追加修复提交并重新推送（不改动 Room/迁移/versionCode）。

### 8.3 已做的静态集成核对（非执行结果）

- 新增工具的抽象契约齐备：`AgentTool` 的 name/description/parameters/execute 均实现；`effectiveCapabilities` 对 inspect 返回 `READ_WORKSPACE`、patch 返回 `WRITE_WORKSPACE+MODIFY_APK`。
- 注册链路：`AgentModule.provideToolRegistry` 增加 `register("apk_smali_patch", …)`；`ToolCatalogMetadata` 增加条目；`ToolCatalogMetadataContractTest` 期望列表已由 15 改为 16，关联工具 `UnpackApk/DexForgeDump/LogHunterControl` 均存在。
- 权限/台账：`MODIFY_APK` 进入 `NON_REMEMBERABLE_CAPABILITIES` 与不可记忆文案；`SideEffectNatureClassifier` 将其列为不可逆写能力，`apk` 加入路径参数键。
- DI：`SmaliModule` 以 `@Binds` 绑定 5 个 Android 服务接口，`SmaliPatchEngine` 由 `@Provides` 构造（无重复 `@Inject` 绑定），`SmaliPatcher` 绑定到引擎；工具经 `@Inject` 注入。
- 越界扫描：提交不含 Room/迁移/`versionCode` 改动、不含 `.so/.zip` 二进制或 revc 产物、不改 Gradle wrapper；`MIN_DEBUG_VERSION_CODE` 仍为 1690。

### 8.4 待回填（CI 成功后）

| 项 | 值 |
|---|---|
| CI run（universal 单测） | 待填 |
| CI run（arm64 debug） | 待填 |
| artifact 文件名/大小 | 待填 |
| 本地保存路径 | 待填 |
| SHA-256 | 待填 |
| aapt2 包名/versionCode/ABI | 待填 |
| apksigner 方案/证书指纹 | 待填 |
| CDN/交付链接 | 待填 |

> 本轮未在本地执行 Gradle、未打包、未下载或执行用户上传的 revc 二进制；工作树中其他 `verify-out/` 历史报告为未跟踪文件，未纳入本次提交。

### 8.5 静态编译就绪修复（提交 `109e9dc1`，2027-01-01）

CI 恢复前用 javap 对 smali/baksmali/dexlib2/apksig 2.5.2/8.2.2 真实签名做了只读核对，并修复 4 处问题（未执行构建）：

1. `SmaliDexRoundtrip` 误用 `MethodReference.getParameterTypes()`（元素为 `CharSequence`，无 `.type`）；改为 `Method.getParameters()` 取 `MethodParameter.type`（2 处）。
2. `SmaliPatchEngine.execute` 存在无 catch/finally 的 `try` 块（Kotlin 语法错误）；移除多余包裹，超时仍由 `withTimeoutOrNull` 处理，`CancellationException` 继续上抛由工具层映射 `CANCELLED`。
3. `ApkSmaliPatchToolTest` 访问了不存在的 `ToolMetadata.description`；改为断言 `AgentTool.description`。
4. 引擎测试期望文件名与 `normalizeOutputName` 实际结果不一致（`my-patched.apk`），修正断言。

javap 核对通过的关键 API：`Baksmali.disassembleDexFile` 两个重载与 `BaksmaliOptions` 字段；`Smali.assemble` 与 `SmaliOptions`；`DexFileFactory.loadDexFile`/`Opcodes`；`ApkSigner`/`ApkVerifier` 构建链与 `Result.isVerifiedUsingV1/V2/V3Scheme`。

仍需 CI/真机确认（非编译问题）：

- smali 2.5.2 传递依赖（guava/commons）与 Gradle 8.14/Kotlin 元数据解析；
- Dagger/Hilt 图（静态无重复绑定，需编译期确认）；
- 负数/大数/浮点字面量在 baksmali 下可能输出十六进制，用户 `oldText` 应以实际反汇编文本为准（后续可做 hex/dec 归一化）；
- 取消/超时测试在阻塞 IO 上的时序稳定性；
- content uri、MediaStore/FileProvider、PackageManager、覆盖安装与 v1/v2 真机验证；
- `SmaliArtifactCleaner` 目前仅绑定，暂无 UI/工具显式清理动作（预留）。

### 8.6 CI 阻断的最终判定与解锁步骤（2027-01-01）

刷新授权（账号 `skamidi0`、ADMIN、scopes 含 `repo/workflow/read:org`）后复测：`GET /actions/permissions` 仍为 `enabled=true`、workflow 均 active、显式 `PUT enabled=true` 成功，但 `workflow_dispatch` 仍返回 **422 `Actions has been disabled for this repository`**，且 push 到匹配 `custom-*` 的分支也不产生任何 run（最近成功运行停在 2026-12-29）。

这与 GitHub 官方文档及近期大量 fork 案例一致：**fork 的 Actions 网页级开关/账号侧受控禁用不反映在 permissions API，API 重新启用无效**。需要用户在浏览器完成：

1. 打开 <https://github.com/skamidi0/AiCode/actions>，若出现 "Workflows aren't being run on this forked repository / I understand my workflows, go ahead and enable them" 横幅，点击启用；
2. 进入各 workflow 页面确认无 "Enable workflow" 按钮（`build-arm64-skimd`、`CI`）；
3. 若网页无横幅且仍 422：属 GitHub 账号/仓库侧限制，需到 <https://support.github.com> 提单，附请求 ID、时间（2027-01-01 00:28–09:05 CST）、仓库为 fork（父 `jieapi/AiCode`）、permissions API 显示 enabled 但 dispatch/push 均不执行；
4. 若解锁后 dispatch 报 403/missing scope：`gh auth refresh -h github.com -s actions`（classic token 的 `actions:write`；当前 scopes 列表未单列 `actions`）。

解锁后 organizer 继续：触发 `build-arm64`（debug）与全量单测（必要时给 `ci.yml` 临时加 `workflow_dispatch` 或走 PR→main），下载 arm64 artifact 做 aapt2/apksigner/sha256 独立复核并回填 8.4/第 9 节。

### 8.7 网页启用后复测仍被拒（2027-01-01 09:1x CST）

用户在 Actions 网页启用后，将 `31c747ba` 镜像推到 `custom-smali-apk-export-phase1`（命中 `build-arm64.yml` 的 `custom-*` push 规则，分支与 SHA 已核对存在）。结果：

- 该分支 `actions/runs` 仍为 **0**，全局最近运行仍停在 2026-12-29；
- `PUT /actions/workflows/434515492/enable` 返回成功（204），但 `workflow_dispatch` 仍 **422 Actions has been disabled for this repository**；
- 本次请求 ID：`8228:24043A:6C023E2:AAAED3E:6B36FD25`（时间 2027-01-01 09:1x CST）；
- token scopes：`admin:repo_hook, audit_log, delete:packages, gist, read:org, repo, workflow, write:packages`（无独立 `actions` scope，但 workflow enable 接口可写，且 push webhook 不依赖 token scope，故主因仍是 GitHub 受控禁用态）。

结论：网页开关与 API enable 均不能解除，符合 GitHub 官方所述"账号/仓库处于 GitHub 受控禁用状态，修改设置无效"，以及 fork 社区同类案例。需：

1. GitHub Support 提单（附本请求 ID、时间、fork 父仓库 `jieapi/AiCode`、permissions API enabled=true 但 dispatch/push 均不执行）；或
2. 对照组：用同一账号新建一个**非 fork** 临时仓库并推送同一 workflow 验证是否仅 fork 受限（若需要，organizer 可在用户确认后用 `gh repo create` 执行）；或
3. 用户明确授权后改用本地构建兜底（当前环境无 ANDROID_HOME/build-tools，且此前约束为以 GitHub Actions 为准，故未自行启动）。

在出现真实 run 之前，8.4 表内 CI/artifact/哈希/CDN 字段保持"待填"，不臆造。远端 `custom-smali-apk-export-phase1` 分支按用户要求保留。
