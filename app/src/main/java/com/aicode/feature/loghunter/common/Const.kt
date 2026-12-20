package com.aicode.feature.loghunter.common

import com.aicode.BuildConfig

/** 全局常量：主程序与 Hook 进程共用，禁止引用 androidx。 */
object Const {

    /**
     * 模块运行时包名：取当前应用 applicationId（debug 变体为 com.skimd.debug，
     * release 为 com.skimd）。桥接 Provider authority、FileProvider authority 与
     * XSharedPreferences 名称都以此为基准，避免写死旧包名导致跨进程读不到配置。
     */
    @JvmField
    val APP_ID: String = BuildConfig.APPLICATION_ID
    const val APP_NAME = "日志猎手"

    /** 主程序配置 */
    const val PREF_MAIN = "loghunter"
    const val KEY_CONFIG = "config_json"

    /** 悬浮窗在目标应用内保存的本地配置（解决虚拟框架下跨进程读不到配置的问题） */
    const val PREF_TARGET = "loghunter_target"

    /** 桥接 Provider authority（Hook 进程回推日志 / 拉取配置）。 */
    const val BRIDGE_AUTHORITY_SUFFIX = ".loghunter.bridge"
    /** 日志分享 FileProvider authority 后缀。 */
    const val FILE_AUTHORITY_SUFFIX = ".loghunter.files"

    @JvmField
    val BRIDGE_AUTHORITY: String = "$APP_ID$BRIDGE_AUTHORITY_SUFFIX"
    @JvmField
    val FILE_AUTHORITY: String = "$APP_ID$FILE_AUTHORITY_SUFFIX"
    const val BRIDGE_METHOD_CONFIG = "读取配置"
    const val BRIDGE_METHOD_PING = "连通测试"
    const val BRIDGE_METHOD_LOGS = "推送日志"
    const val BRIDGE_METHOD_STATUS = "上报状态"
    const val BRIDGE_METHOD_COMMAND = "取命令"
    const val BRIDGE_KEY_TOKEN = "令牌"
    const val BRIDGE_KEY_JSON = "数据"

    /** 下载目录镜像根（Android 10+ 走 MediaStore，无需存储权限） */
    const val MIRROR_ROOT = "日志猎手"
    const val MIRROR_CONFIG_NAME = "配置同步.json"

    /**
     * 捕获方式（3.0 重定义，消除「只能抓一次」的误解）：
     * - 实时捕获（默认）：注入后**立即**开始连续记录，日志实时写入文件与面板，
     *   永远不会自动停止，可随时手动「暂停 / 继续」。想录多久录多久。
     * - 主动捕获：注入后**先不记录**，必须手动点「开始」才记录；
     *   可设「时长 / 最多条数」，到点或到量自动停止并提示——停止后还能再次开始，
     *   不是只能抓一次。
     */
    const val CAPTURE_REALTIME = "实时捕获（注入即记录，一直不停，实时刷新）"
    const val CAPTURE_ACTIVE = "主动捕获（手动开始后才记录，可设时长/条数自动停）"

    /** 旧版「被动捕获」常量名，行为等同于实时捕获；读取到旧配置时自动迁移，勿在新代码中使用 */
    const val CAPTURE_PASSIVE = "被动捕获（注入后自动记录）"

    val CAPTURE_MODES = listOf(CAPTURE_REALTIME, CAPTURE_ACTIVE)

    /** 三种模式的一句话说明（配置页 / 设置页 spinner 下方展示，新手向） */
    val CAPTURE_DESCS = mapOf(
        CAPTURE_REALTIME to
                "实时捕获：一注入进去就开始连续记录，日志实时写文件、面板实时刷新，永远不会自动停。" +
                "想停就手动点「暂停」，再点「继续」。适合长时间观察、边操作边看日志。",
        CAPTURE_ACTIVE to
                "主动捕获：注入后先待命，等你点「开始」才记录；可设定时长的上限（秒）与条数上限，" +
                "到点或到量自动停止并提示。停完之后可以再点「开始」抓下一段，并不是只能抓一次。",
        CAPTURE_PASSIVE to
                "被动捕获：3.0 之前的旧名字，行为与「实时捕获」完全相同，读取旧配置时会自动改名为实时捕获。"
    )

    /** 注入方案 */
    const val MODE_METHOD = "打印方法调用"
    const val MODE_PARAMS = "打印参数"
    const val MODE_RESULT = "打印返回值"
    const val MODE_TRACE = "全量追踪"
    const val MODE_STACK = "调用堆栈"
    const val MODE_COST = "耗时统计"
    const val MODE_CRASH = "异常捕获"
    const val MODE_FIELD = "字段读写"
    const val MODE_ALL = "全部记录"

    val MODES = listOf(MODE_METHOD, MODE_PARAMS, MODE_RESULT, MODE_TRACE, MODE_STACK, MODE_COST, MODE_CRASH, MODE_FIELD, MODE_ALL)

    val LEVELS = listOf("V", "D", "I", "W", "E")

    /** 日志格式模板（可用占位符见格式化实现） */
    const val DEFAULT_FORMAT = "[TIME] [LEVEL] [PID]:[TID] [THREAD]\n[CLASS] -> [METHOD]\n参数: [PARAMS]\n返回: [RESULT]\n异常: [THROW]\n耗时: [COST] 毫秒\n堆栈:\n[STACK]\n--------------------"

    /** 极简模板：与原版注入器输出风格一致 */
    const val SIMPLE_FORMAT = "[TIME] [CLASS]\n->[METHOD]\n[PARAMS][RESULT][THROW]--------------------"

    /** 单行模板：适合实时面板 */
    const val LINE_FORMAT = "[TIME] [CLASS].[METHOD]"

    // ==================== 3.0 采集分流（dex 与 SO 彻底分离） ====================

    /** 采集通道标识 */
    const val CHANNEL_DEX = "dex"
    const val CHANNEL_SO = "so"

    /** 采集目录名 */
    const val DIR_DEX = "dex日志"
    const val DIR_SO = "SO日志"
    /** 脱壳产出目录 */
    const val DIR_UNPACK = "脱壳产出"

    /** 文件名中的通道标记 */
    const val TAG_DEX = "dex"
    const val TAG_SO = "SO"

    /** 3.0 默认输出路径：dex 走 dex日志 子目录，文件名带 -dex 标记 */
    const val DEFAULT_PATH = "[EXT_FILES]/日志猎手/[PACKAGE]/file/dex日志/[DATE]-[TIME]-[APP]-dex.log"
    /** 3.0 SO 通道输出路径：SO日志 子目录，文件名带 -SO 标记 */
    const val SO_PATH = "[EXT_FILES]/日志猎手/[PACKAGE]/file/SO日志/[DATE]-[TIME]-[APP]-SO.log"

    const val LEGACY_PATH = "[SDCARD]/MT2/logs/[PACKAGE]-[TIME].log"

    const val TOKEN_COUNT = 24

    // ==================== 3.0 运行时插入 / 脱壳 ====================

    /**
     * 脱壳方案 ID（内置 4 种，可在设置中按需开启）：
     * - M1 内存扫描：GG 修改器同款原理，全内存搜索 DEX 魔数后校验并整体 dump；
     * - M2 ClassLoader 拦截：hook ClassLoader 构造与 loadClass，捕获运行时加载的 dex；
     * - M3 DexFile 隐藏 API 拦截：通过 DexFile.openDexFile 反射路径截取 File 对象；
     * - M4 mCookie 派：读取 native 层 mCookie 指针链（/proc/self/mem）还原 dex 内存。
     */
    const val UNPACK_MEMSCAN = "M1-内存扫描"
    const val UNPACK_CLASSLOADER = "M2-类加载拦截"
    const val UNPACK_DEXFILE = "M3-DexFile拦截"
    const val UNPACK_COOKIE = "M4-mCookie派生"

    val UNPACK_METHODS = listOf(UNPACK_MEMSCAN, UNPACK_CLASSLOADER, UNPACK_DEXFILE, UNPACK_COOKIE)
    val UNPACK_DEFAULT = setOf(UNPACK_MEMSCAN)

    /** 设置界面展示用的方案名（与 UNPACK_METHODS 一一对应） */
    val UNPACK_LABELS = mapOf(
        UNPACK_MEMSCAN to "M1 内存扫描（推荐）",
        UNPACK_CLASSLOADER to "M2 类加载拦截",
        UNPACK_DEXFILE to "M3 DexFile 拦截",
        UNPACK_COOKIE to "M4 mCookie 派生"
    )

    /** 设置界面展示用的一句话说明 */
    val UNPACK_DESCS = mapOf(
        UNPACK_MEMSCAN to "GG 修改器同款原理：全内存搜 DEX 魔数，校验后整体 dump，与壳的加载方式无关",
        UNPACK_CLASSLOADER to "hook BaseDexClassLoader 构造，对「从 APK 动态加载 dex」的壳立竿见影",
        UNPACK_DEXFILE to "hook DexFile 构造（隐藏 API），直接拿 File 对象复制",
        UNPACK_COOKIE to "读 art::DexFile 的 mCookie 指针按内存布局还原，魔数校验兜底"
    )

    /** 单次 dump 的 dex 体积下限/上限，过滤误命中 */
    const val UNPACK_MIN_DEX = 4 * 1024L
    const val UNPACK_MAX_DEX = 64L * 1024 * 1024

    /** DEX 文件头魔数 dex\n035\0 */
    val DEX_MAGIC = byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00)
    /** file_size 字段在 DEX 头内的偏移 */
    const val DEX_OFF_SIZE = 32

    // ==================== 3.0 Flutter 全栈适配 ====================

    const val FLUTTER_SO = "libflutter.so"
    /** 常见 Flutter 宿主包名特征（用于识别 Flutter 应用） */
    val FLUTTER_PACKAGES = listOf("io.flutter", "flutter")
    /** Flutter Java 侧桥接类 */
    const val FLUTTER_METHOD_CHANNEL = "io.flutter.plugin.common.MethodChannel"
    /** Dart AOT 快照（Flutter 应用的「dex」，业务逻辑基本都在这里面） */
    const val FLUTTER_APP_SO = "libapp.so"
}
