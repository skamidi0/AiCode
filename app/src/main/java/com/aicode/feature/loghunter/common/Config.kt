package com.aicode.feature.loghunter.common

import org.json.JSONArray
import org.json.JSONObject

/** 单个目标应用的注入配置。 */
data class Profile(
    var enabled: Boolean = true,
    /** 注入方案（见 Const.MODES） */
    var mode: String = Const.MODE_TRACE,

    // ===== 捕获方式 =====
    /** 见 Const.CAPTURE_MODES：实时捕获（默认，连续记录不停）/ 主动捕获（手动开始） */
    var captureMode: String = Const.CAPTURE_REALTIME,
    /** 主动捕获：录制时长（秒，0 表示不限，到点自动停止） */
    var activeDurationSec: Int = 0,
    /** 主动捕获：最多记录条数（0 表示不限） */
    var activeMaxRecords: Int = 0,

    // ===== 提示 =====
    /** 注入成功后在目标应用内弹提示 */
    var showInjectToast: Boolean = true,
    /** 打开面板时提示日志文件路径 */
    var showPathToast: Boolean = true,
    /** 主程序显示状态通知 */
    var notifyEnabled: Boolean = true,

    // ===== 类与方法过滤 =====
    /** 需要注入的类，一行一个，支持 * 通配，以 ! 开头表示排除 */
    var classInclude: String = "",
    var classExclude: String = "",
    var methodInclude: String = "",
    var methodExclude: String = "^<clinit>\$",
    var hookCtor: Boolean = true,
    var hookClinit: Boolean = false,
    var hookField: Boolean = false,
    /** 是否处理系统类（android.** / java.** 等）。2.3 起默认开启：dex 默认全量抓取；嫌卡/怕白屏就在「排除的类」里排除系统类名 */
    var hookSystem: Boolean = true,

    // ===== 记录内容 =====
    var recordParams: Boolean = true,
    var recordResult: Boolean = true,
    var recordThrowable: Boolean = true,
    var recordCost: Boolean = true,
    var recordThread: Boolean = true,
    var recordStack: Boolean = false,
    var stackDepth: Int = 8,
    var deepString: Boolean = true,
    var maxParams: Int = 8,
    var maxStringLen: Int = 512,

    // ===== 进程与性能 =====
    var onlyMainProcess: Boolean = true,
    /** 分身框架里的克隆进程（:puppet、:clone 等）也放行，避免“仅主进程”把目标拦掉 */
    var allowVirtualProcess: Boolean = true,
    var processInclude: String = "",
    var processExclude: String = "",
    var sampleRate: Int = 1,
    var slowThresholdMs: Int = 0,
    var delayStartMs: Int = 0,
    var maxHookClasses: Int = 80,
    /** 单个类最多挂载多少方法（防止超大类把应用拖死） */
    var maxMethodsPerClass: Int = 40,
    /** 总共最多挂载多少方法 */
    var maxTotalMethods: Int = 2000,
    /**
     * 安全模式（2.3 起默认**关闭**）：开启后类名过滤为空时只处理目标应用自身的包名，绝不碰系统与三方库。
     * 默认关闭 = dex 全量抓取；这是用户主动选择的策略，嫌卡可回来开启，或在「排除的类」里收敛。
     */
    var safeMode: Boolean = false,
    /**
     * 精确方法清单（在「方法选择器」里挑的，键格式：类名#方法名(参数描述符)返回值）。
     * **非空时只注入这些方法** —— 这是避免「全是系统无用函数日志」的关键。
     */
    var explicitMethods: MutableList<String> = mutableListOf(),
    /** 过滤掉编译器生成、生命周期回调、简单 getter/setter 这类没有业务价值的方法 */
    var skipTrivial: Boolean = true,
    /** 方法体最小指令数（越大越偏向真正的业务逻辑） */
    var minMethodSize: Int = 3,
    /** 异步挂载：放到后台线程做，避免拖慢类加载导致白屏/卡死 */
    var asyncInstrument: Boolean = true,
    var ratePerSec: Int = 800,
    var dedupe: Boolean = false,
    /**
     * 调用链重建（高级功能，默认关）。
     * 用 ThreadLocal 调用栈为每次进入分配 callId/父 callId/深度，
     * 开销远低于「记录调用堆栈」，可长期开启；开启后日志页可按父子关系展示调用树。
     */
    var callChain: Boolean = false,
    /**
     * so 层日志（3.0 起默认**关闭**）：记录目标进程的 native 库活动——
     * System.loadLibrary / System.load / Runtime.loadLibrary0 的调用（参数、结果、耗时、异常），
     * 以及周期性 /proc/self/maps 快照对比发现的「新加载 / 消失的 so」。
     * 3.0 起与 dex 日志彻底分离采集，需在「通用设置」中手动开启。
     */
    var soLog: Boolean = false,
    /** so 排除规则：一行一个 so 名模式（支持 * 通配，匹配基名），命中则不记录。默认排除系统库 */
    var soExclude: String = ("libc.so\nlibc++.so\nlibc++_shared.so\nlibart.so\nlibart-compiler.so\nlibart-disassembler.so\n" +
            "libandroid_runtime.so\nlibandroidfw.so\nlibbinder.so\nlibbinder_ndk.so\nlibcutils.so\nlibutils.so\nliblog.so\n" +
            "libbase.so\nlibunwind.so\nlibunwindstack.so\nlibbacktrace.so\nlibvndksupport.so\nlibhidlbase.so\nlibhwbinder.so\n" +
            "libz.so\nlibssl.so\nlibcrypto.so\nlibselinux.so\nlibpackagelistparser.so\nlibprocessgroup.so\nlibqdutils.so\n" +
            "libnativehelper.so\nlibnativebridge.so\nlibnativeloader.so\nlibjnigraphics.so\nlibmediandk.so\nlibstagefright.so\n" +
            "libmedia.so\nlibmediautils.so\nlibgui.so\nlibui.so\nlibhwui.so\nlibEGL.so\nlibGLESv1_CM.so\nlibGLESv2.so\n" +
            "libvulkan.so\nlibetal.so\nlibfmq.so\nlibsysutils.so\nlibnetd_client.so\nlibqqb_service.so\nlibicuuc.so\n" +
            "libicui18n.so\nlibsqlite.so\nlibwebviewchromium.so\nlibchromium_android_linker.so\nlibdvm.so\nlibjavacore.so\n" +
            "libopenjdk.so\nlibadbconnection.so\nlibadb.so\nlibvorbisidec.so\nlibwilhelm.so\nlibopensles.so\nlibinput.so\n" +
            "libsensor.so\nlibhardware.so\nlibhardware_legacy.so\nlibpower.so\nlibsuspend.so\nlibbootanimation.so\nlibdl.so\n" +
            "liblinker.so\nlibc_malloc_debug.so\nlibc_bionic.so\nlibc++abi.so\nlibgccdemangle.so\nlibclang_rt.asan.so\n" +
            "libvintf.so\nlibaidl.so\nlibpq.so\nlibqrng.so\nlibsparse.so\nlibspeexresampler.so\nlibtinyalsa.so\n" +
            "libtinycompress.so\nlibtinyxml2.so\nlibvfat.so\nlibwaparse.so\nlibwebrtc_audio_preprocessing.so\n" +
            "libyuv.so\nlibheif.so\nlibavc_*.so\nlibhevc_*.so\nlibtextclassifier*.so\nlibjnihooks*.so\nlibxposed_*.so\n" +
            "libpine.so\nliblh_inject.so\nlibmtguard.so\nlibDexHelper*.so\nlibshella*.so\nlibnesec*.so"),
    /** so 快照扫描间隔（毫秒），0 表示只记录主动加载、不做 maps 周期对比 */
    var soScanMs: Int = 3000,
    /**
     * 运行时插入 / 动态脱壳（3.0 高级功能，默认关）。
     * 开启后对加固应用在内存层直接记录并尝试还原 dex，产出保存到「脱壳产出」目录。
     * unpackMethods 为启用的方案集合，取值见 Const.UNPACK_METHODS（M1 内存扫描 / M2 类加载拦截 /
     * M3 DexFile 拦截 / M4 mCookie 派生）。
     */
    var unpackEnabled: Boolean = false,
    var unpackMethods: MutableSet<String> = mutableSetOf(Const.UNPACK_MEMSCAN),
    /** 小于该体积的 dex 命中直接丢弃（过滤误命中），默认 4KB */
    var unpackMinSize: Int = (Const.UNPACK_MIN_DEX / 1024).toInt(),
    /**
     * Flutter 全栈适配（3.0 高级功能，默认开）。
     * 检测到 libflutter.so 后自动：hook Java 侧 MethodChannel.invokeMethod 记录两侧调用，
     * 并对 libapp.so 做内存快照 dump，方便定位 Dart 层逻辑。
     */
    var flutterAdapt: Boolean = true,
    /**
     * 业务 Hook 规则包（高级功能，默认一个都不开）。
     * 取值见 RulePack.CATALOG 的 ID：sql / sp / intent / okhttp / webview / crypto。
     * 开启后只记录这些业务事件，适合「不想看系统噪声、只要业务数据」的场景。
     */
    var rulePacks: MutableList<String> = mutableListOf(),
    /**
     * MT 管理器式「插桩打印」规则（3.1 新增，默认空）。
     * 仅对 **APK 静态注入**生效：dexlib2 在匹配的调用点/字段点插入打印指令，
     * 运行到该位置时把上下文写进日志管道。典型用途：字符串解密、密钥打印。
     * 规则编辑见主程序「该应用配置 → 插桩打印规则」。
     */
    var printRules: MutableList<PrintRule> = mutableListOf(),
    /**
     * 自动脱敏（高级功能，默认关）。开启后手机号/身份证/邮箱/token/长串密钥
     * 在写入任何出口前统一替换；redactFields 是字段名黑名单（逗号分隔）。
     */
    var redact: Boolean = false,
    var redactFields: String = "password,passwd,pwd,token,secret,apikey,api_key,authorization,cookie",
    /**
     * 崩溃现场快照（F6，3.1 新增，默认开）。
     * 目标应用崩溃时，把「崩溃栈 + 环形缓冲里的最近日志 + 当前配置 + 设备信息」
     * 打成 zip 落到「下载/日志猎手/」，事隔几天也能还原现场。
     * 只在崩溃瞬间动作一次，平时零开销；关掉后崩溃仍会记日志，只是不打包。
     */
    var crashSnapshot: Boolean = true,
    /**
     * 条件记录规则（F4「条件断点」，3.1 新增，默认空 = 不启用）。
     * 在提交前求值：所有启用的规则都命中（AND）才记录，把全量抓取的噪声压下去。
     * 规则编辑见主程序「该应用配置 → 性能与限流 → 条件记录」。
     */
    var conditionRules: MutableList<CondRule> = mutableListOf(),

    // ===== 输出 =====
    var logLevel: String = "D",
    var tagPrefix: String = "日志猎手",

    // ===== 运行期动态规则（悬浮窗内可增删） =====
    var blockMethods: List<String> = emptyList(),
    var focusMethods: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("mode", mode)
        put("captureMode", captureMode)
        put("activeDurationSec", activeDurationSec)
        put("activeMaxRecords", activeMaxRecords)
        put("showInjectToast", showInjectToast)
        put("showPathToast", showPathToast)
        put("notifyEnabled", notifyEnabled)
        put("classInclude", classInclude)
        put("classExclude", classExclude)
        put("methodInclude", methodInclude)
        put("methodExclude", methodExclude)
        put("hookCtor", hookCtor)
        put("hookClinit", hookClinit)
        put("hookField", hookField)
        put("hookSystem", hookSystem)
        put("recordParams", recordParams)
        put("recordResult", recordResult)
        put("recordThrowable", recordThrowable)
        put("recordCost", recordCost)
        put("recordThread", recordThread)
        put("recordStack", recordStack)
        put("stackDepth", stackDepth)
        put("deepString", deepString)
        put("maxParams", maxParams)
        put("maxStringLen", maxStringLen)
        put("onlyMainProcess", onlyMainProcess)
        put("allowVirtualProcess", allowVirtualProcess)
        put("processInclude", processInclude)
        put("processExclude", processExclude)
        put("sampleRate", sampleRate)
        put("slowThresholdMs", slowThresholdMs)
        put("delayStartMs", delayStartMs)
        put("maxHookClasses", maxHookClasses)
        put("maxMethodsPerClass", maxMethodsPerClass)
        put("maxTotalMethods", maxTotalMethods)
        put("safeMode", safeMode)
        put("explicitMethods", org.json.JSONArray().apply { explicitMethods.forEach { put(it) } })
        put("skipTrivial", skipTrivial)
        put("minMethodSize", minMethodSize)
        put("asyncInstrument", asyncInstrument)
        put("ratePerSec", ratePerSec)
        put("dedupe", dedupe)
        put("callChain", callChain)
        put("soLog", soLog)
        put("soExclude", soExclude)
        put("soScanMs", soScanMs)
        put("unpackEnabled", unpackEnabled)
        put("unpackMethods", org.json.JSONArray().apply { unpackMethods.forEach { put(it) } })
        put("unpackMinSize", unpackMinSize)
        put("flutterAdapt", flutterAdapt)
        put("logLevel", logLevel)
        put("tagPrefix", tagPrefix)
        putList(this, "blockMethods", blockMethods)
        putList(this, "focusMethods", focusMethods)
        putList(this, "rulePacks", rulePacks)
        put("printRules", org.json.JSONArray().apply { printRules.forEach { put(it.toJson()) } })
        put("redact", redact)
        put("redactFields", redactFields)
        put("crashSnapshot", crashSnapshot)
        put("conditionRules", org.json.JSONArray().apply { conditionRules.forEach { put(it.toJson()) } })
    }

    companion object {
        /**
         * 就地覆盖：配置晚到时，直接把新值写进**同一个对象**，
         * 已安装的 Hook 回调持有的是这个对象的引用，因此改完立即生效，无需重启应用。
         */
        fun copyInto(target: Profile, o: Profile) {
            target.enabled = o.enabled
            target.mode = o.mode
            target.captureMode = o.captureMode
            target.activeDurationSec = o.activeDurationSec
            target.activeMaxRecords = o.activeMaxRecords
            target.showInjectToast = o.showInjectToast
            target.showPathToast = o.showPathToast
            target.notifyEnabled = o.notifyEnabled
            target.classInclude = o.classInclude
            target.classExclude = o.classExclude
            target.methodInclude = o.methodInclude
            target.methodExclude = o.methodExclude
            target.hookCtor = o.hookCtor
            target.hookClinit = o.hookClinit
            target.hookField = o.hookField
            target.hookSystem = o.hookSystem
            target.recordParams = o.recordParams
            target.recordResult = o.recordResult
            target.recordThrowable = o.recordThrowable
            target.recordCost = o.recordCost
            target.recordThread = o.recordThread
            target.recordStack = o.recordStack
            target.stackDepth = o.stackDepth
            target.deepString = o.deepString
            target.maxParams = o.maxParams
            target.maxStringLen = o.maxStringLen
            target.onlyMainProcess = o.onlyMainProcess
            target.allowVirtualProcess = o.allowVirtualProcess
            target.processInclude = o.processInclude
            target.processExclude = o.processExclude
            target.sampleRate = o.sampleRate
            target.slowThresholdMs = o.slowThresholdMs
            target.delayStartMs = o.delayStartMs
            target.maxHookClasses = o.maxHookClasses
            target.maxMethodsPerClass = o.maxMethodsPerClass
            target.maxTotalMethods = o.maxTotalMethods
            target.safeMode = o.safeMode
            target.explicitMethods = ArrayList(o.explicitMethods)
            target.skipTrivial = o.skipTrivial
            target.minMethodSize = o.minMethodSize
            target.asyncInstrument = o.asyncInstrument
            target.ratePerSec = o.ratePerSec
            target.dedupe = o.dedupe
            target.callChain = o.callChain
            target.soLog = o.soLog
            target.soExclude = o.soExclude
            target.soScanMs = o.soScanMs
            target.unpackEnabled = o.unpackEnabled
            target.unpackMethods = HashSet(o.unpackMethods)
            target.unpackMinSize = o.unpackMinSize
            target.flutterAdapt = o.flutterAdapt
            target.logLevel = o.logLevel
            target.tagPrefix = o.tagPrefix
            target.blockMethods = ArrayList(o.blockMethods)
            target.focusMethods = ArrayList(o.focusMethods)
            target.rulePacks = ArrayList(o.rulePacks)
            target.printRules = o.printRules.map { it.copy() }.toMutableList()
            target.redact = o.redact
            target.redactFields = o.redactFields
            target.crashSnapshot = o.crashSnapshot
            target.conditionRules = o.conditionRules.map { it.copy() }.toMutableList()
        }

        /**
         * P1-9 修复：Profile 是 data class，自动生成的 copy() 是**浅拷贝**——
         * unpackMethods（MutableSet）/ rulePacks / explicitMethods / blockMethods /
         * focusMethods（MutableList）在新旧 Profile 间共享同一集合实例。
         * ConfigStore.setScope 用 defaultProfile.copy() 生成各应用配置，之后
         * ConfigActivity / SettingsFragment 原地 add/remove 就会改到共享集合：
         * 给应用 A 加一个脱壳方案，默认配置和所有 B/C/D 的应用配置一起变。
         * 深拷贝统一走 copyInto（其集合拷贝已是深拷语义）。
         */
        fun deepCopy(p: Profile): Profile = Profile().also { copyInto(it, p) }

        fun fromJson(o: JSONObject): Profile = Profile().apply {
            enabled = o.bool("enabled", enabled)
            mode = o.str("mode", mode)
            captureMode = o.str("captureMode", captureMode)
            // 3.0 迁移：旧配置里的「被动捕获」与实时捕获行为完全一致，统一改名，
            // 避免配置页 spinner 选不中、用户误以为没有实时模式
            if (captureMode == Const.CAPTURE_PASSIVE) captureMode = Const.CAPTURE_REALTIME
            activeDurationSec = o.integer("activeDurationSec", activeDurationSec)
            activeMaxRecords = o.integer("activeMaxRecords", activeMaxRecords)
            showInjectToast = o.bool("showInjectToast", showInjectToast)
            showPathToast = o.bool("showPathToast", showPathToast)
            notifyEnabled = o.bool("notifyEnabled", notifyEnabled)
            classInclude = o.str("classInclude", classInclude)
            classExclude = o.str("classExclude", classExclude)
            methodInclude = o.str("methodInclude", methodInclude)
            methodExclude = o.str("methodExclude", methodExclude)
            hookCtor = o.bool("hookCtor", hookCtor)
            hookClinit = o.bool("hookClinit", hookClinit)
            hookField = o.bool("hookField", hookField)
            hookSystem = o.bool("hookSystem", hookSystem)
            recordParams = o.bool("recordParams", recordParams)
            recordResult = o.bool("recordResult", recordResult)
            recordThrowable = o.bool("recordThrowable", recordThrowable)
            recordCost = o.bool("recordCost", recordCost)
            recordThread = o.bool("recordThread", recordThread)
            recordStack = o.bool("recordStack", recordStack)
            stackDepth = o.integer("stackDepth", stackDepth)
            deepString = o.bool("deepString", deepString)
            maxParams = o.integer("maxParams", maxParams)
            maxStringLen = o.integer("maxStringLen", maxStringLen)
            onlyMainProcess = o.bool("onlyMainProcess", onlyMainProcess)
            allowVirtualProcess = o.bool("allowVirtualProcess", allowVirtualProcess)
            processInclude = o.str("processInclude", processInclude)
            processExclude = o.str("processExclude", processExclude)
            sampleRate = o.integer("sampleRate", sampleRate)
            slowThresholdMs = o.integer("slowThresholdMs", slowThresholdMs)
            delayStartMs = o.integer("delayStartMs", delayStartMs)
            maxHookClasses = o.integer("maxHookClasses", maxHookClasses)
            maxMethodsPerClass = o.integer("maxMethodsPerClass", maxMethodsPerClass)
            maxTotalMethods = o.integer("maxTotalMethods", maxTotalMethods)
            safeMode = o.bool("safeMode", safeMode)
            explicitMethods = toStrList(o.optJSONArray("explicitMethods")).toMutableList()
            skipTrivial = o.bool("skipTrivial", skipTrivial)
            minMethodSize = o.integer("minMethodSize", minMethodSize)
            asyncInstrument = o.bool("asyncInstrument", asyncInstrument)
            ratePerSec = o.integer("ratePerSec", ratePerSec)
            dedupe = o.bool("dedupe", dedupe)
            callChain = o.bool("callChain", callChain)
            soLog = o.bool("soLog", soLog)
            soExclude = o.str("soExclude", soExclude)
            soScanMs = o.integer("soScanMs", soScanMs)
            unpackEnabled = o.bool("unpackEnabled", unpackEnabled)
            unpackMethods = toStrList(o.optJSONArray("unpackMethods")).toMutableSet()
            unpackMinSize = o.integer("unpackMinSize", unpackMinSize)
            flutterAdapt = o.bool("flutterAdapt", flutterAdapt)
            logLevel = o.str("logLevel", logLevel)
            tagPrefix = o.str("tagPrefix", tagPrefix)
            blockMethods = o.strList("blockMethods")
            focusMethods = o.strList("focusMethods")
            rulePacks = o.strList("rulePacks").toMutableList()
            printRules = o.optJSONArray("printRules")?.let { arr ->
                val out = ArrayList<PrintRule>()
                var i = 0
                while (i < arr.length()) {
                    arr.optJSONObject(i)?.let { out.add(PrintRule.fromJson(it)) }
                    i++
                }
                out
            }?.toMutableList() ?: mutableListOf()
            redact = o.bool("redact", redact)
            redactFields = o.str("redactFields", redactFields)
            // F6 崩溃现场快照：旧配置没有该字段时默认开（只在崩溃时动作，代价仅一次打包）
            crashSnapshot = o.bool("crashSnapshot", crashSnapshot)
            // F4 条件记录：旧配置没有该字段时 optJSONArray 返回 null → 空列表（不启用）
            conditionRules = o.optJSONArray("conditionRules")?.let { arr ->
                val out = ArrayList<CondRule>()
                var i = 0
                while (i < arr.length()) {
                    arr.optJSONObject(i)?.let { out.add(CondRule.fromJson(it)) }
                    i++
                }
                out
            }?.toMutableList() ?: mutableListOf()
        }

        /** 依据方案预设一键套用（用户仍可单独微调） */
        fun applyPreset(p: Profile) {
            when (p.mode) {
                Const.MODE_METHOD -> {
                    p.recordParams = false; p.recordResult = false; p.recordCost = false
                    p.recordStack = false; p.recordThrowable = true
                }
                Const.MODE_PARAMS -> {
                    p.recordParams = true; p.recordResult = false; p.recordCost = false
                    p.recordStack = false; p.recordThrowable = true
                }
                Const.MODE_RESULT -> {
                    p.recordParams = false; p.recordResult = true; p.recordCost = false
                    p.recordStack = false; p.recordThrowable = true
                }
                Const.MODE_TRACE -> {
                    p.recordParams = true; p.recordResult = true; p.recordCost = true
                    p.recordStack = false; p.recordThrowable = true
                }
                Const.MODE_STACK -> {
                    p.recordParams = true; p.recordResult = true; p.recordCost = true
                    p.recordStack = true; p.recordThrowable = true
                }
                Const.MODE_COST -> {
                    p.recordParams = false; p.recordResult = false; p.recordCost = true
                    p.recordStack = false; p.recordThrowable = false
                    p.slowThresholdMs = if (p.slowThresholdMs > 0) p.slowThresholdMs else 50
                }
                Const.MODE_CRASH -> {
                    p.recordParams = true; p.recordResult = false; p.recordCost = false
                    p.recordStack = true; p.recordThrowable = true
                    p.stackDepth = maxOf(p.stackDepth, 16)
                }
                Const.MODE_FIELD -> {
                    p.hookField = true; p.recordParams = false; p.recordResult = true; p.recordCost = false
                }
                Const.MODE_ALL -> {
                    p.recordParams = true; p.recordResult = true; p.recordCost = true
                    p.recordStack = true; p.recordThrowable = true
                    p.hookCtor = true; p.hookClinit = true; p.hookField = true
                }
            }
        }
    }
}

/** 悬浮窗配置。 */
data class FloatConfig(
    var enabled: Boolean = true,
    /**
     * 悬浮窗注入方式。P3-1：auto/overlay/decor 三态是历史设计遗留，
     * 「全局悬浮窗」分支从未实现，当前一律按页面内注入运行（见 FloatController 类注释）；
     * 字段保留仅为兼容旧配置文件，UI 不暴露。
     */
    var mode: String = "auto",
    var ballSize: Int = 52,
    var ballAlpha: Int = 85,
    var snapEdge: Boolean = true,
    var showBallOnStart: Boolean = true,
    var autoHideSec: Int = 0,
    var panelHeight: Int = 62,
    var theme: String = "dark",
    var fontSize: Int = 12,
    var autoScroll: Boolean = true,
    var showTime: Boolean = true,
    var showThread: Boolean = true,
    var showCost: Boolean = true,
    var ballText: String = "日志",
    var onlyRecordWhenOpen: Boolean = false,
    // 音量键三连唤醒
    var volumeEnabled: Boolean = true,
    var volumeKey: String = "any",
    var volumeCount: Int = 3,
    /** 相邻两次按键允许的最大间隔（毫秒）。按三下只需每下间隔不超过这个值，比“全部挤在固定窗口内”宽松得多 */
    var volumeGapMs: Int = 700,
    /** 兼容旧字段：整体窗口（毫秒） */
    var volumeWindowMs: Int = 3000,
    /** 长按音量键多少毫秒也能唤出（0 表示关闭）。部分应用会吃掉短按，长按更可靠 */
    var volumeLongPressMs: Int = 1200,
    /** 按键被目标应用吃掉时，仍然用「页面内注入 + 生命周期回调」兜底唤出 */
    var hookFallbackKeys: Boolean = true,
    var volumeConsume: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("mode", mode)
        put("ballSize", ballSize)
        put("ballAlpha", ballAlpha)
        put("snapEdge", snapEdge)
        put("showBallOnStart", showBallOnStart)
        put("autoHideSec", autoHideSec)
        put("panelHeight", panelHeight)
        put("theme", theme)
        put("fontSize", fontSize)
        put("autoScroll", autoScroll)
        put("showTime", showTime)
        put("showThread", showThread)
        put("showCost", showCost)
        put("ballText", ballText)
        put("onlyRecordWhenOpen", onlyRecordWhenOpen)
        put("volumeEnabled", volumeEnabled)
        put("volumeKey", volumeKey)
        put("volumeCount", volumeCount)
        put("volumeWindowMs", volumeWindowMs)
        put("volumeGapMs", volumeGapMs)
        put("volumeLongPressMs", volumeLongPressMs)
        put("hookFallbackKeys", hookFallbackKeys)
        put("volumeConsume", volumeConsume)
    }

    companion object {
        fun fromJson(o: JSONObject): FloatConfig = FloatConfig().apply {
            enabled = o.bool("enabled", enabled)
            mode = o.str("mode", mode)
            ballSize = o.integer("ballSize", ballSize)
            ballAlpha = o.integer("ballAlpha", ballAlpha)
            snapEdge = o.bool("snapEdge", snapEdge)
            showBallOnStart = o.bool("showBallOnStart", showBallOnStart)
            autoHideSec = o.integer("autoHideSec", autoHideSec)
            panelHeight = o.integer("panelHeight", panelHeight)
            theme = o.str("theme", theme)
            fontSize = o.integer("fontSize", fontSize)
            autoScroll = o.bool("autoScroll", autoScroll)
            showTime = o.bool("showTime", showTime)
            showThread = o.bool("showThread", showThread)
            showCost = o.bool("showCost", showCost)
            ballText = o.str("ballText", ballText)
            onlyRecordWhenOpen = o.bool("onlyRecordWhenOpen", onlyRecordWhenOpen)
            volumeEnabled = o.bool("volumeEnabled", volumeEnabled)
            volumeKey = o.str("volumeKey", volumeKey)
            volumeCount = o.integer("volumeCount", volumeCount)
            volumeWindowMs = o.integer("volumeWindowMs", volumeWindowMs)
            volumeGapMs = o.integer("volumeGapMs", volumeGapMs)
            volumeLongPressMs = o.integer("volumeLongPressMs", volumeLongPressMs)
            hookFallbackKeys = o.bool("hookFallbackKeys", hookFallbackKeys)
            volumeConsume = o.bool("volumeConsume", volumeConsume)
        }
    }
}

/** 日志输出配置。 */
data class OutputConfig(
    var writeFile: Boolean = true,
    /** 日志格式模板 */
    var format: String = Const.DEFAULT_FORMAT,
    /** dex 通道路径模板，支持占位符：见 PathTokens */
    var pathTemplate: String = Const.DEFAULT_PATH,
    /** SO 通道路径模板（3.0 新增，与 dex 彻底分离：SO日志 子目录 + -SO 文件名标记） */
    var soPathTemplate: String = Const.SO_PATH,
    var rotateBytes: Int = 8 * 1024 * 1024,
    var keepFiles: Int = 12,
    var rotateDaily: Boolean = true,
    var logcat: Boolean = true,
    /** 同步到「下载/日志猎手」，Android 10+ 走 MediaStore，无需存储权限 */
    var mirrorDownloads: Boolean = true,
    var mirrorEveryMs: Int = 2000,
    /** 通过 ContentProvider 推回主程序（实时日志） */
    var bridgeApp: Boolean = true,
    var bridgeEveryMs: Int = 1500,
    var bufferSize: Int = 3000
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("writeFile", writeFile)
        put("format", format)
        put("pathTemplate", pathTemplate)
        put("soPathTemplate", soPathTemplate)
        put("rotateBytes", rotateBytes)
        put("keepFiles", keepFiles)
        put("rotateDaily", rotateDaily)
        put("logcat", logcat)
        put("mirrorDownloads", mirrorDownloads)
        put("mirrorEveryMs", mirrorEveryMs)
        put("bridgeApp", bridgeApp)
        put("bridgeEveryMs", bridgeEveryMs)
        put("bufferSize", bufferSize)
    }

    companion object {
        fun fromJson(o: JSONObject): OutputConfig = OutputConfig().apply {
            writeFile = o.bool("writeFile", writeFile)
            format = o.str("format", format)
            pathTemplate = o.str("pathTemplate", pathTemplate)
            soPathTemplate = o.str("soPathTemplate", soPathTemplate)
            rotateBytes = o.integer("rotateBytes", rotateBytes)
            keepFiles = o.integer("keepFiles", keepFiles)
            rotateDaily = o.bool("rotateDaily", rotateDaily)
            logcat = o.bool("logcat", logcat)
            mirrorDownloads = o.bool("mirrorDownloads", mirrorDownloads)
            mirrorEveryMs = o.integer("mirrorEveryMs", mirrorEveryMs)
            bridgeApp = o.bool("bridgeApp", bridgeApp)
            bridgeEveryMs = o.integer("bridgeEveryMs", bridgeEveryMs)
            bufferSize = o.integer("bufferSize", bufferSize)
        }
    }
}

/** 主程序界面配置。 */
data class UiConfig(
    var theme: String = "auto",
    var fontSize: Int = 14,
    var newestFirst: Boolean = true,
    var highlight: String = "",
    var exportFormat: String = "txt"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("theme", theme)
        put("fontSize", fontSize)
        put("newestFirst", newestFirst)
        put("highlight", highlight)
        put("exportFormat", exportFormat)
    }

    companion object {
        fun fromJson(o: JSONObject): UiConfig = UiConfig().apply {
            theme = o.str("theme", theme)
            fontSize = o.integer("fontSize", fontSize)
            newestFirst = o.bool("newestFirst", newestFirst)
            highlight = o.str("highlight", highlight)
            exportFormat = o.str("exportFormat", exportFormat)
        }
    }
}

/** 全局配置：主程序写入，Hook 进程读取。 */
data class GlobalConfig(
    var version: Int = 1,
    var enabled: Boolean = true,
    var token: String = "",
    var defaultProfile: Profile = Profile(),
    /** 作用域：key 为包名；scopeAll 为 true 时对所有应用生效（3.0 默认开启，不再依赖先手动选定目标） */
    var scopes: MutableMap<String, Profile> = mutableMapOf(),
    /**
     * 是否对所有应用生效（3.0 起默认**开启**：Hook 机制与目标应用解耦，
     * 不再需要用户先手动选定目标；作用域列表此时作为「额外精细配置」而非「准入开关」）。
     * 默认配置 = 实时捕获 + 全选 dex 兼容模式。
     */
    var scopeAll: Boolean = true,
    /**
     * 配置一条通道都读不到时，是否仍按默认方案注入（3.0 起默认**开启**：
     * 分身 / 虚拟机 / APK 离线注入场景存储常常隔离，这是救命开关）。
     */
    var fallbackInject: Boolean = true,
    /** 不注入时在目标应用内弹提示说明原因 */
    var showSkipToast: Boolean = true,
    /**
     * 用户导入的自定义规则包（F1）：与内置包同构，登记在此；
     * 是否挂载由各 Profile 的 rulePacks 勾选决定（内置 id 与自定义 id 共用同一列表）。
     */
    var customPacks: MutableList<PackDef> = mutableListOf(),
    var float: FloatConfig = FloatConfig(),
    var output: OutputConfig = OutputConfig(),
    var ui: UiConfig = UiConfig(),
    var updatedAt: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("version", version)
        put("enabled", enabled)
        put("token", token)
        put("defaultProfile", defaultProfile.toJson())
        val sc = JSONObject()
        scopes.forEach { (k, v) -> sc.put(k, v.toJson()) }
        put("scopes", sc)
        put("scopeAll", scopeAll)
        put("fallbackInject", fallbackInject)
        put("showSkipToast", showSkipToast)
        put("customPacks", JSONArray().apply { customPacks.forEach { put(it.toJson()) } })
        put("float", float.toJson())
        put("output", output.toJson())
        put("ui", ui.toJson())
        put("updatedAt", updatedAt)
    }

    fun inScope(pkg: String): Boolean = scopeAll || scopes.containsKey(pkg)

    fun profileFor(pkg: String): Profile = scopes[pkg] ?: defaultProfile

    companion object {
        /** 一条配置通道都没读到时的标记 */
        const val NO_CONFIG = "无配置（未读到主程序配置）"

        fun fromJson(o: JSONObject): GlobalConfig = GlobalConfig().apply {
            version = o.integer("version", version)
            enabled = o.bool("enabled", enabled)
            token = o.str("token", token)
            if (o.has("defaultProfile")) defaultProfile = Profile.fromJson(o.getJSONObject("defaultProfile"))
            val sc = o.optJSONObject("scopes")
            if (sc != null) {
                val map = mutableMapOf<String, Profile>()
                sc.keys().forEach { k -> map[k] = Profile.fromJson(sc.getJSONObject(k)) }
                scopes = map
            }
            scopeAll = o.bool("scopeAll", scopeAll)
            fallbackInject = o.bool("fallbackInject", fallbackInject)
            showSkipToast = o.bool("showSkipToast", showSkipToast)
            // F1 自定义规则包：逐条容错解析，单条坏数据不拖垮整份配置
            customPacks = o.optJSONArray("customPacks")?.let { arr ->
                val out = ArrayList<PackDef>()
                var i = 0
                while (i < arr.length()) {
                    arr.optJSONObject(i)?.let { jo ->
                        runCatching { PackDef.fromJson(jo) }.getOrNull()?.let { out.add(it) }
                    }
                    i++
                }
                out
            }?.toMutableList() ?: mutableListOf()
            if (o.has("float")) float = FloatConfig.fromJson(o.getJSONObject("float"))
            if (o.has("output")) output = OutputConfig.fromJson(o.getJSONObject("output"))
            if (o.has("ui")) ui = UiConfig.fromJson(o.getJSONObject("ui"))
            updatedAt = o.optLong("updatedAt", 0L)
        }

        fun default(): GlobalConfig = GlobalConfig().apply {
            Profile.applyPreset(defaultProfile)
            updatedAt = System.currentTimeMillis()
        }
    }

}

internal fun toStrList(arr: org.json.JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = ArrayList<String>()
    var i = 0
    while (i < arr.length()) {
        out.add(arr.optString(i, ""))
        i++
    }
    return out.filter { it.isNotBlank() }
}
