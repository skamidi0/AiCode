package com.aicode.feature.dexforge.domain

/** 壳库目录：厂商保护层、DEX 落点、推荐扫描链路、专项脚本与默认引擎。 */
data class PackerCatalogEntry(
    val id: String,
    val vendor: String,
    val alias: String,
    val difficulty: String,
    val enterprise: Boolean,
    val protections: List<String>,
    val dexLocation: String,
    val chain: List<String>,
    val script: String,
    val engineId: String,
    val waitBonusSec: Int,
    val note: String,
    val evidence: List<String>
)

/** 脚本目录展示元数据；脚本本体仍来自 APK assets/dexforge/scripts。 */
data class ScriptCatalogEntry(
    val name: String,
    val title: String,
    val summary: String,
    val tag: String
)

object DexForgeCatalog {

    val packers: List<PackerCatalogEntry> = listOf(
        PackerCatalogEntry(
            id = "qihoo-360",
            vendor = "360 加固",
            alias = "Qihoo 360",
            difficulty = "中",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "VMP", "反调试", "签名校验", "完整性校验"),
            dexLocation = "libjiagu 在 native 层解密，把 DEX 放进匿名内存（常见 [anon:dalvik-DEX data]）；部分版本先落盘到私有目录再 mmap。解密延迟触发，启动后需要多等几秒。",
            chain = listOf("eBPF uprobe", "内存映射", "深度扫描", "私有目录", "VDEX"),
            script = "03_packer_360.js",
            engineId = DexForgeEngine.EBPF.id,
            waitBonusSec = 4,
            note = "360 常见 code_item 抽取；eBPF uprobe 是候选首选，AUTO 会结合 Root、资产和壳特征判断，attach 失败后再走内存映射、深度扫描与私有目录，VMP 方法体需要单独逆向。",
            evidence = listOf("libjiagu", "libjiagu_art", "libjiagu_x86", "libprotectclass")
        ),
        PackerCatalogEntry(
            id = "tencent-legu",
            vendor = "腾讯乐固",
            alias = "Tencent Legu",
            difficulty = "中",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试", "完整性校验"),
            dexLocation = "libshella / libshellx 在 native 接管 Application，解密后的 DEX 多进入匿名映射或 memfd；Stub 加载后再触发 ART 加载。",
            chain = listOf("内存映射", "深度扫描", "私有目录", "VDEX"),
            script = "06_vendor_stub.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 3,
            note = "优先监听 Stub/Wrapper 类加载，加载瞬间抓解密段；Hook ClassLoader 可补充漏网 DEX。",
            evidence = listOf("libshella", "libshellx", "libshell-super", "0oo00l111l1l", "libtosprotection")
        ),
        PackerCatalogEntry(
            id = "bangcle",
            vendor = "梆梆加固",
            alias = "Bangcle / SecNeo",
            difficulty = "中",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试", "签名校验"),
            dexLocation = "libsecexe / libsecmain 解密后的 DEX 常位于匿名内存或应用私有目录；Stub 类加载后才交付 ART。",
            chain = listOf("内存映射", "深度扫描", "私有目录"),
            script = "06_vendor_stub.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 3,
            note = "SecNeo 家族变体较多，私有目录与匿名内存两条链路都要保留。",
            evidence = listOf("libdexhelper", "libsecexe", "libsecmain", "secneo", "libddog")
        ),
        PackerCatalogEntry(
            id = "ijiami",
            vendor = "爱加密",
            alias = "Ijiami",
            difficulty = "中",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试"),
            dexLocation = "libexec / libexecmain 在 native 层还原 DEX，常见匿名 Dalvik 段；部分样本把缓存 DEX 写到私有目录。",
            chain = listOf("eBPF uprobe", "内存映射", "深度扫描", "私有目录"),
            script = "06_vendor_stub.js",
            engineId = DexForgeEngine.EBPF.id,
            waitBonusSec = 3,
            note = "启动后等待 Stub 完成解密；eBPF uprobe 是指令抽取候选，AUTO 会按壳特征和运行状态判断，无产物时再做增量 maps 扫描，不要只依赖首轮 maps。",
            evidence = listOf("libexec.so", "libexecmain", "ijiami.dat", "ijiami")
        ),
        PackerCatalogEntry(
            id = "netease-yd",
            vendor = "网易易盾",
            alias = "NetEase Yidun",
            difficulty = "中高",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试", "完整性校验"),
            dexLocation = "libnesec / libnqshield 保护下的 DEX 多在匿名映射或加密缓存文件中，加载后由 ART 读取。",
            chain = listOf("深度扫描", "内存映射", "私有目录"),
            script = "06_vendor_stub.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 3,
            note = "防护会观察调试与 Root 痕迹；先使用反检测辅助脚本，再做多轮增量内存扫描。",
            evidence = listOf("libnesec", "libnqshield")
        ),
        PackerCatalogEntry(
            id = "alibaba-sec",
            vendor = "阿里聚安全",
            alias = "Alibaba Mobisec",
            difficulty = "中",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试", "签名校验"),
            dexLocation = "libmobisec 解密后的 DEX 通常落在匿名 Dalvik 段；安装目录与 OAT 缓存可作为补充落点。",
            chain = listOf("内存映射", "私有目录", "VDEX"),
            script = "06_vendor_stub.js",
            engineId = DexForgeEngine.MAPPING.id,
            waitBonusSec = 3,
            note = "静态 classes.dex 多为壳 DEX，业务 DEX 需要运行时内存或私有目录链路。",
            evidence = listOf("libmobisec", "libmobisec.so")
        ),
        PackerCatalogEntry(
            id = "baidu-protect",
            vendor = "百度加固",
            alias = "Baidu Protect",
            difficulty = "中",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试"),
            dexLocation = "libbaiduprotect 解密后的 DEX 常见匿名内存段，部分版本先写入私有目录缓存再 mmap。",
            chain = listOf("内存映射", "深度扫描", "私有目录"),
            script = "06_vendor_stub.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 3,
            note = "多进程样本需要分别扫描每个进程的 maps，不能只取主进程 PID。",
            evidence = listOf("libbaiduprotect", "baiduprotect")
        ),
        PackerCatalogEntry(
            id = "naga",
            vendor = "娜迦",
            alias = "Naga / Fdog",
            difficulty = "中",
            enterprise = false,
            protections = listOf("DEX 加密", "SO 壳", "反调试"),
            dexLocation = "libfdog / libedog 解密后的业务 DEX 多在匿名内存；类加载瞬间最容易截获明文。",
            chain = listOf("深度扫描", "类加载 Hook", "匿名内存"),
            script = "02_loader_hook.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 2,
            note = "Loader Hook 与匿名内存扫描配合，可覆盖延迟加载的业务类。",
            evidence = listOf("libfdog", "libedog")
        ),
        PackerCatalogEntry(
            id = "dingxiang",
            vendor = "顶象",
            alias = "Dingxiang",
            difficulty = "中高",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试", "完整性校验"),
            dexLocation = "libx3g 保护下的 DEX 多为匿名映射；加固缓存文件可能落在应用私有目录。",
            chain = listOf("深度扫描", "私有目录", "类加载 Hook"),
            script = "02_loader_hook.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 3,
            note = "业务类可能分批加载，建议开启多轮增量扫描。",
            evidence = listOf("libx3g", "libx3g.so")
        ),
        PackerCatalogEntry(
            id = "dexprotector",
            vendor = "DexProtector",
            alias = "DexProtector",
            difficulty = "高",
            enterprise = true,
            protections = listOf("DEX 加密", "签名校验", "完整性校验", "反调试"),
            dexLocation = "DEX 可被加密或运行时重组；明文通常只在 ART 加载窗口出现在内存映射中。",
            chain = listOf("内存映射", "深度扫描", "VDEX"),
            script = "02_loader_hook.js",
            engineId = DexForgeEngine.MAPPING.id,
            waitBonusSec = 3,
            note = "方法体与字符串保护不影响 DEX 镜像抓取；后续分析仍需单独处理保护逻辑。",
            evidence = listOf("dexprotector", "libdexprotector")
        ),
        PackerCatalogEntry(
            id = "appsealing",
            vendor = "AppSealing",
            alias = "AppSealing",
            difficulty = "中高",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试"),
            dexLocation = "libappsealing 接管后的 DEX 多进入匿名内存；Stub 加载与类加载窗口是主要抓取时机。",
            chain = listOf("深度扫描", "私有目录", "类加载 Hook"),
            script = "02_loader_hook.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 3,
            note = "先反检测，再启动目标并等待加固完成，最后执行多轮扫描。",
            evidence = listOf("libappsealing", "appsealing")
        ),
        PackerCatalogEntry(
            id = "virbox",
            vendor = "Virbox",
            alias = "Virbox Protector",
            difficulty = "高",
            enterprise = true,
            protections = listOf("SO 壳", "VMP", "反调试", "完整性校验"),
            dexLocation = "DEX 落点取决于上层打包方式；native 保护库通常需要单独从内存重组 ELF。",
            chain = listOf("深度扫描", "匿名内存", "SO 转储"),
            script = "04_so_dump.js",
            engineId = DexForgeEngine.SO.id,
            waitBonusSec = 3,
            note = "若目标重点是分析保护壳原生逻辑，优先转储 SO；业务 DEX 仍回退内存扫描。",
            evidence = listOf("libvdog", "virbox")
        ),
        PackerCatalogEntry(
            id = "kiwi-security",
            vendor = "几维安全",
            alias = "Kiwi Security",
            difficulty = "中高",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "VMP", "反调试"),
            dexLocation = "libkwscmm / libkwscr 保护下的 DEX 多在匿名内存；VMP 保护的方法体不会随 DEX 明文恢复。",
            chain = listOf("深度扫描", "匿名内存", "反检测"),
            script = "05_antidetect.js",
            engineId = DexForgeEngine.DEEP.id,
            waitBonusSec = 3,
            note = "DEX 镜像可抓取；被 VMP 虚拟化的方法需要后续原生或字节码单独逆向。",
            evidence = listOf("libkwscmm", "libkwscr")
        ),
        PackerCatalogEntry(
            id = "coral",
            vendor = "珊瑚灵御",
            alias = "Coral Reef",
            difficulty = "中",
            enterprise = true,
            protections = listOf("DEX 加密", "SO 壳", "反调试"),
            dexLocation = "libcoral 相关保护下的 DEX 常见匿名 Dalvik 段；Stub 类加载后交付 ART。",
            chain = listOf("内存映射", "深度扫描", "类加载 Hook"),
            script = "06_vendor_stub.js",
            engineId = DexForgeEngine.MAPPING.id,
            waitBonusSec = 2,
            note = "厂商变体以实际 maps、私有目录和 Stub 类名为准。",
            evidence = listOf("libcoral", "coralreef")
        )
    )

    val scripts: List<ScriptCatalogEntry> = listOf(
        ScriptCatalogEntry(
            name = "01_universal_dexdump.js",
            title = "通用内存 DEX 转储",
            summary = "在目标进程内扫描 /proc/self/maps，定位 DEX / Dalvik 映射并回传完整镜像，适配绝大多数壳。",
            tag = "通用"
        ),
        ScriptCatalogEntry(
            name = "02_loader_hook.js",
            title = "类加载器 Hook",
            summary = "Hook DexClassLoader、InMemoryDexClassLoader、DexFile 与 DexPathList，加载瞬间截取明文 DEX。",
            tag = "通用"
        ),
        ScriptCatalogEntry(
            name = "03_packer_360.js",
            title = "360 加固专项",
            summary = "针对 libjiagu / StubApp：关闭常见调试检测、监听类加载器并执行多轮内存扫描。",
            tag = "360"
        ),
        ScriptCatalogEntry(
            name = "04_so_dump.js",
            title = "Native SO 转储",
            summary = "把壳的 native 库从内存重组为完整 ELF，供 IDA、Ghidra 等原生分析工具使用。",
            tag = "SO"
        ),
        ScriptCatalogEntry(
            name = "05_antidetect.js",
            title = "反检测辅助",
            summary = "在 dump 期间压制常见 Root、调试与框架检测，降低壳主动杀进程的概率；只做温和 Java 层拦截。",
            tag = "辅助"
        ),
        ScriptCatalogEntry(
            name = "06_vendor_stub.js",
            title = "厂商 Stub 监听",
            summary = "监听各企业加固的 Stub / Wrapper 类加载；壳接管 Application 后触发内存扫描，抓取刚解密的 DEX。",
            tag = "厂商"
        )
    )

    fun scriptEntry(name: String): ScriptCatalogEntry =
        scripts.firstOrNull { it.name == name } ?: scripts.first()
}
