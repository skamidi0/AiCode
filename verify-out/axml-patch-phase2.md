# 二进制 AXML 字符串/属性值编辑二期（实验性）验证报告

- 分支：`feature/axml-patch-phase2`（自一期 HEAD `63c28870e137794160025dfd49cedf89db2559f3` 切出）
- 工具：`apk_axml_patch`（inspect / patch）
- 范围：仅 AXML 最小闭环；**不**铺开 AAB/split、native so、IR/CFG、完整方法编辑 UI、revc 二进制集成。
- 默认仅 debug，不触发 R8；复用一期“仅替换目标 ZIP 条目 → 保序重打包 → 删除旧签名 → STORED 4 字节对齐 → v1/v2 签名 → 导出/备份”链路。

> 状态：实现与本地静态自检完成；单元测试 / CI / 独立 artifact 核验结果在文末“CI 与产物核验”回填。本文件不预先宣称全绿。

## 1. 实现清单

### 1.1 领域层（纯 JVM）

- `domain/axml/AxmlErrorCode.kt`：AXML 稳定错误码 + 中文建议；`NOT_SUPPORTED` 按 `reason` 细分。
- `domain/axml/AxmlStringPool.kt`：UTF-16/UTF-8 字符串池解析、长度前缀编解码、等长原地覆盖、保结构重建（数量/顺序/偏移表项数/resource map/styles 不变，styles 原样搬迁）。
- `domain/axml/AxmlDocument.kt`：顶层/字符串池/resource map/XML chunk 遍历；节点规范路径（同名兄弟 `[n]`）、属性（名/命名空间/前缀/原始值/类型/字符串索引/可编辑性/阻断原因）、文本段建模。
- `domain/axml/AxmlBinaryEditor.kt`：仅对可编辑字符串索引做手术；结构串、非字符串类型、样式串变长拒绝；等长就地、变长重建，顶层 size 同步。
- `domain/axml/AxmlTargetResolver.kt`：唯一 `oldValue` 匹配、`nodePath+attrName/attrIndex`、`textIndex`、`stringIndex` 定位；0 匹配 `NO_MATCH`、多处 `AMBIGUOUS_MATCH`（带 `candidates`）、节点/属性缺失、`oldValue` 与定位值一致性校验、池去重共享索引告警。
- `domain/AxmlPatchTypes.kt`：`AxmlPatchRequest`、inspect 视图、`AxmlPatchOutcome`（含 `details`、机器可读 JSON）。
- `domain/AxmlPatchEngine.kt`：输入解析/备份/超时取消/条目作用域校验/解析/定位/重编码自检/仅替换目标 ZIP 条目/对齐/签名/导出降级；失败不产出 APK。

### 1.2 工具、DI、UI、文档

- Agent 工具：`feature/agent/domain/tool/axml/AxmlPatchTool.kt`（`apk_axml_patch`，inspect 只读、patch 单次确认 + `MODIFY_APK`）。
- 注册：`di/AgentModule.kt`；DI：`feature/smali/di/AxmlModule.kt`（独立 `axml-patch` 产物目录，复用一期 resolver/key/package/exporter）。
- 目录契约：`ToolCatalogMetadata.kt` 新增 `apk_axml_patch`；`ToolCatalogMetadataContractTest` 期望 16→17。
- 设置页：`presentation/AxmlPatchInfoCard.kt` 挂入 `UnpackSection`；一期卡片措辞改为“resources.arsc 不支持，AXML 用 apk_axml_patch”。
- 错误码文档：`docs-site/docs/guide/error-codes.md` 新增 AXML 章节。
- 机器契约：`verify-out/axml-tool-contract.json`。
- `ToolResult.Error` 增加可选 `details: JsonObject?`（`@EncodeDefault(NEVER)`，null 不序列化，不影响既有错误 JSON）。

## 2. 支持/拒绝边界

### 2.1 支持

- 条目：根 `AndroidManifest.xml`（默认）与 `res/**/*.xml`；二进制 AXML（magic `0x0003`/headerSize 8）。
- 值：`dataType=0x03` 且索引可编辑的属性值，以及文本/CDATA 字符串。
- 定位：唯一值匹配；`nodePath` + `attrName`/`attrIndex`；`textIndex`；直接 `stringIndex`；`oldValue` 与定位器同时给出时做一致性校验。
- 编码：优先等记录长原地覆盖；否则按原顺序/索引重建字符串池（styles 原样搬迁；带样式串改变码元数时保守拒绝）。

### 2.2 明确拒绝（稳定码 + 中文建议 + 机器 `details`）

| 需求 | 错误码 | `details.reason` |
| --- | --- | --- |
| 整数/布尔/引用/维度等非字符串属性 | `NOT_SUPPORTED` | `non_string_typed_value` |
| 元素名/属性名/命名空间/resource map 结构串 | `NOT_SUPPORTED` | `structural_string` |
| 样式串改变字符数（避免 span 失效） | `NOT_SUPPORTED` | `styled_string_length_change` |
| 新增字符串索引 | `NOT_SUPPORTED` | `add_string_index`（当前结构不支持） |
| 新增节点/属性 | `NOT_SUPPORTED` | `add_node_or_attribute` |
| 新增资源文件/条目 | `NOT_SUPPORTED` | `add_resource_file` |
| 编辑 resources.arsc | `NOT_SUPPORTED` | `resources_arsc` |
| 主题/资源引用重映射 | `NOT_SUPPORTED` | `resource_reference_remap` |
| 非 res/xml 条目/其它文件 | `AXML_ENTRY_UNSUPPORTED` | `unsupported_entry` |
| 路径逃逸（`..`/绝对/反斜杠/盘符） | `PATH_ESCAPE` | `entry` |
| 非二进制/损坏/截断 | `AXML_NOT_BINARY` / `AXML_CORRUPT` | — |
| 0 匹配 / 多处 / 节点或属性缺失 | `NO_MATCH` / `AMBIGUOUS_MATCH` / `NODE_NOT_FOUND` / `ATTRIBUTE_NOT_FOUND` | `candidates` 等 |
| 超时/取消/导出失败 | `TIMEOUT` / `CANCELLED` / `EXPORT_FAILED` | — |

> 说明：当前实现对“新增字符串索引/节点/属性/资源文件、resources.arsc、引用重映射”的请求，会在入口/定位/编辑各阶段返回上述明确错误，而不是静默改写或伪造成功。

## 3. 测试（新增，纯 JVM，包 `com.aicode.feature.smali`）

- `AxmlStringPoolTest`：真实 UTF-16 池解析/原样重建；变长与空串重建后索引/顺序不变；手工 UTF-8 池（多字节、双长度前缀）编解码/重建。
- `AxmlDocumentEditTest`：真实 manifest 节点/属性/类型解析；唯一值变长替换后再解析且其它串不变；等长原地覆盖仅目标记录字节变化；节点+attrIndex 定位；重复值歧义；无匹配；结构串/引用类型拒绝；节点/属性缺失；空串 newValue；非二进制/截断/越界。
- `AxmlPatchEngineTest`：端到端签名 APK——仅目标条目变化、其它条目解压字节与条目顺序保持、旧签名删除、MANIFEST.MF 裁剪、STORED 4 字节对齐、apksig v1+v2 校验、导出与 SHA-256、备份；`res/xml` 条目作用域；路径逃逸/绝对路径/反斜杠/盘符；条目缺失；resources.arsc；非二进制/损坏；超时；inspect 条目与分页。
- `AxmlPatchToolTest`：action/apk 参数、空串 newValue 保留、inspect JSON、歧义/不支持错误码与 `details`、取消映射。

> 遗留测试隔离：沿用一期在 CI 上对 `ToolPermissionPolicyEngineTest`、`StatefulAgentWorkflowTest` 的临时 `/tmp` 移出（不删除、不提交、不改写）。本期未新增对遗留测试的删除或篡改。

## 4. 复用一期 APK 链路

- 打包：`AlignedApkPacker`（保序、保留压缩方式、删 `META-INF/*.SF/.RSA/.DSA/.EC`、裁剪 `MANIFEST.MF`、STORED 4 字节对齐）。
- 签名：`SmaliApkSigner`（apksig v1+v2，minSdk 24），签名后 `verifyOrThrow`。
- 导出：`SmaliExporter` 最佳努力；失败时应用内产物仍可分享，结果带 `warnings`，不把导出失败伪造成成功。
- 备份/产物：`SmaliArtifactStore`，独立根 `filesDir/axml-patch/<sha256>/<时间戳>/`，`original.apk` 保留；默认输出 `<stem>-axml-debug.apk`，重名追加 `(2)`。

## 5. 已知限制与待上机验证

- 真机 SAF 选文件、真实 APK 汇编（含 DEFLATED 压缩流重编码）、覆盖安装、资源渲染（label/图标等）、不同 Android 版本的 v1/v2 签名兼容性，均**待上机验证**；JVM 单测与 apksig 校验不能替代真机安装。
- 字符串池去重导致同一索引被多处引用时，替换会影响全部引用；当前不支持“拆分”为新索引（属新增字符串，明确拒绝）。
- 带样式 span 的字符串仅允许等 UTF-16 码元数替换；变长样式串保守拒绝。
- 不支持新增资源/资源 ID、resources.arsc、主题引用重映射、AAB/split、native so、IR/CFG、完整方法编辑 UI、revc 二进制集成。

## 6. CI 与独立 artifact 核验（回填区）

- 触发分支 / Run URL / Run ID：待 CI。
- 测试结果：待 CI（`com.aicode.feature.smali*`）。
- Artifact：SHA-256、`aapt2 dump badging`（package/versionCode/ABI/minSdk/targetSdk）、`apksigner verify --verbose --print-certs`（v1/v2/证书）、`zipalign -c -v 4` 等价检查：待下载 artifact 后回填。

## 7. 关键命令证据（本地）

- 仓库根：`/home/user/Doubao/chats/38455949757646338/src/aicode-custom`
- 分支基点：`63c28870e137794160025dfd49cedf89db2559f3`
- 真实 AXML 夹具：`app/src/test/resources/smali/AndroidManifest.xml`（20784B，UTF-16，156 串，resource map 38 项；`package` 为可编辑字符串，`label/theme` 为引用类型应拒绝）。
- 本机核验工具（仅用于下载产物后独立核验，未在 CI 外跑 Gradle）：`/home/user/android-sdk/build-tools/35.0.0/{aapt2,apksigner,zipalign}`。
- 按要求：本地不运行 Gradle；构建/测试以 GitHub Actions 为准。
