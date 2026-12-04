# Android 逆向分析流程

AiCode 的逆向模块先做样本分诊，再按框架选择静态工具；加固样本需要 Root 内存通道时，再进入脱壳诊断与内存 dump。

## 推荐顺序

1. **样本分诊：ReverseTriage**
   - 解析 APK、XAPK、APKS、APKM 和 split APK。
   - 识别 Flutter、React Native、Cordova/Capacitor、Xamarin、MAUI、Compose/原生 Kotlin。
   - 汇总 Manifest 组件、权限、深度链接线索、网络栈、第三方 SDK、原生库和混淆程度。
   - 提取 Base URL、完整 URL/API 路径、认证/密钥候选，以及 DEX 字符串中的类/方法/字段引用线索。
   - 输出 `report.md` 与 `report.json`，供后续 Agent 轮次直接引用。

2. **静态分析**
   - `Ddc`：DEX/APK 反编译为 Java。
   - `DexSql`：按类、方法、字符串和调用关系做 SQL 查询。
   - `DexFinder`：检索方法、字段、字符串和调用链；可结合 mapping.txt 反混淆。
   - `R2`：DEX、ELF 和 `.so` 二进制反汇编。
   - `Dae`：Flutter `libapp.so` / Dart AOT snapshot 专项分析。

3. **加固样本处理：UnpackApk / UnpackDiagnose**
   - `static`：免 Root，只提取现有 DEX；加固包通常只能拿到壳 DEX。
   - `memory`：Root 读取目标进程内存，先 eBPF 采样回填，再保留内存扫描兜底。
   - `UnpackDiagnose`：预检 Root、包名、进程、内存可读性、eBPF 资产和 DEX 产物状态，避免把失败笼统归结为 Frida 不可用。

## 边界说明

- 静态规则只报告字符串、Manifest 和 API 线索，不能证明运行时一定发起了请求或存在可利用漏洞。
- Shizuku / shell uid 不能读取其他进程内存；跨进程内存 dump 需要 Root 或目标进程内注入通道。
- Kotlin metadata 名称恢复、Dalvik 控制流图和污点分析属于后续深度能力；当前版本先保留规则化提取和统一报告。
