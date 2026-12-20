package com.aicode.feature.loghunter.data

import android.content.Context
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.hook.Matcher
import org.jf.dexlib2.DexFileFactory
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.Opcodes
import org.jf.dexlib2.builder.MutableMethodImplementation
import org.jf.dexlib2.builder.instruction.BuilderInstruction11x
import org.jf.dexlib2.builder.instruction.BuilderInstruction12x
import org.jf.dexlib2.builder.instruction.BuilderInstruction21c
import org.jf.dexlib2.builder.instruction.BuilderInstruction35c
import org.jf.dexlib2.iface.ClassDef
import org.jf.dexlib2.iface.Method
import org.jf.dexlib2.iface.MethodImplementation
import org.jf.dexlib2.iface.instruction.FiveRegisterInstruction
import org.jf.dexlib2.iface.instruction.Instruction
import org.jf.dexlib2.iface.instruction.OneRegisterInstruction
import org.jf.dexlib2.iface.instruction.ReferenceInstruction
import org.jf.dexlib2.iface.instruction.RegisterRangeInstruction
import org.jf.dexlib2.iface.reference.FieldReference
import org.jf.dexlib2.iface.reference.MethodReference
import org.jf.dexlib2.iface.reference.Reference
import org.jf.dexlib2.iface.reference.TypeReference
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference
import org.jf.dexlib2.immutable.reference.ImmutableStringReference
import org.jf.dexlib2.writer.io.FileDataStore
import org.jf.dexlib2.writer.pool.DexPool
import com.aicode.feature.loghunter.common.PrintRule
import com.aicode.feature.loghunter.common.PrintRules
import com.aicode.feature.loghunter.hook.HookEnv
import org.jf.dexlib2.builder.BuilderInstruction
import org.jf.dexlib2.iface.ExceptionHandler
import org.jf.dexlib2.iface.TryBlock
import org.jf.dexlib2.iface.debug.DebugItem
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Modifier
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * APK 离线注入器（免 Root、免 Xposed/LSPosed、免任何框架）。
 *
 * 流程：读取已安装应用的 APK → 用 dexlib2 在每个匹配方法的开头插入日志调用 →
 * 把注入运行时（LogInject 等）作为新 dex 追加 → 重新打包 → v1+v2 签名 → 得到可安装的「修改版」。
 * 这正对应「原版 / 修改版」样本：装上修改版后自带方法日志、页面内悬浮球与三连音量键唤出。
 *
 * 插入的指令形如（方法最开头，不触碰参数寄存器，不改动原有控制流）：
 *   const-string v0, "com.foo.Bar"
 *   const-string v1, "baz"
 *   invoke-static {v0, v1}, Lcom/aicode/feature/loghunter/inject/LogInject;->enter(String,String)V
 *   const-string v1, "baz#参数1"
 *   invoke-static {v0, v1, pX}, ...LogInject->enterPI(String,String,I)V
 *
 * 3.0 安全加固：
 * · 签名密钥不再打进 APK（旧版 assets/inject.p12 + 固定口令可被任意提取复用），
 *   改为首次注入时在本机生成 RSA-2048 自签名密钥并持久化（见 [SelfSignedCert]）；
 * · 运行时 dex 由「整包抽 com.loghunter.**」改为**从 LogInject 出发的精确可达性分析**，
 *   排除 Xposed 入口（类级别接口依赖）、Pine 进程内注入、androidx UI 等无关类。
 */
object ApkInjector {

    const val RUNTIME = "Lcom/aicode/feature/loghunter/inject/LogInject;"
    private const val STR = "Ljava/lang/String;"

    /** 精确抽取的起点：注入版运行时入口 */
    private const val ROOT_RUNTIME = "Lcom/aicode/feature/loghunter/inject/LogInject;"

    /**
     * 运行时 dex 的排除清单（类名前缀）：
     * · HookEntry —— Xposed 入口，类级别实现 IXposedHookLoadPackage，缺类即崩；
     * · Hookers / XposedHooker / PineHooker —— 动态 Hook 后端，注入版全部走静态注入，不需要；
     * · root 包 —— Pine 进程内注入（root 专用）；
     * · ui 包 —— 主程序界面（androidx）。
     * 这些类在注入版里永不被执行，排除后运行时 dex 零框架依赖。
     */
    private val RUNTIME_BLOCKLIST = listOf(
        "Lcom/aicode/feature/loghunter/hook/HookEntry;",
        "Lcom/aicode/feature/loghunter/hook/Hookers;",
        "Lcom/aicode/feature/loghunter/hook/XposedHooker;",
        "Lcom/aicode/feature/loghunter/hook/PineHooker;",
        "Lcom/aicode/feature/loghunter/root/",
        "Lcom/aicode/feature/loghunter/ui/"
    )

    class Stat {
        var classes = 0
        var methods = 0
        var skipped = 0
        /** MT 打印规则插入的打印点个数（调用点 + 字段点） */
        var printSites = 0
    }

    fun inject(
        ctx: Context,
        srcApk: String,
        outApk: File,
        cfg: Profile,
        log: (String) -> Unit
    ): Boolean {
        val stat = Stat()
        val work = File(ctx.cacheDir, "inject_${System.currentTimeMillis()}").apply { mkdirs() }
        return try {
            log("源 APK：$srcApk")

            // 1) 逐 dex 注入
            val dexNames = ZipFile(srcApk).use { zf ->
                zf.entries().toList().filter { it.name.endsWith(".dex") }.map { it.name }.sorted()
            }
            log("发现 ${dexNames.size} 个 dex：${dexNames.joinToString("、")}")
            val replaced = LinkedHashMap<String, File>()
            dexNames.forEach { name ->
                val tmp = File(work, name.substringAfterLast('/'))
                ZipFile(srcApk).use { zf ->
                    zf.getInputStream(zf.getEntry(name)).use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    }
                }
                val out = File(work, "new_" + tmp.name)
                if (injectDex(tmp, out, cfg, stat, log)) replaced[name] = out
            }
            log("注入统计：${stat.classes} 个类 / ${stat.methods} 个方法（${stat.skipped} 个方法因寄存器不足跳过）")

            // 2) 抽取注入运行时（精确可达性分析），写成新的 dex
            val runtime = File(work, "runtime.dex")
            val hasRuntime = writeRuntimeDex(ctx, runtime, log = log)

            // 3) 重新打包
            val packed = File(work, "packed.apk")
            pack(srcApk, replaced, if (hasRuntime) runtime else null, packed)
            log("已重新打包：${packed.length() / 1024} KB")

            // 4) 签名（本机生成的密钥，见 SelfSignedCert）
            if (!sign(ctx, packed, outApk, log)) return false
            log("完成：${outApk.absolutePath}（${outApk.length() / 1024} KB）")
            true
        } catch (t: Throwable) {
            log("注入失败：$t")
            false
        } finally {
            // P3-7 修复：旧实现每次注入遗留 cacheDir/inject_<时间戳> 整个目录
            // （含解压的 dex、重打包的 APK），大 APK 场景几次注入就占几百 MB。统一清理。
            runCatching { work.deleteRecursively() }
        }
    }

    // ===== dex 注入 =====

    private fun injectDex(src: File, dst: File, cfg: Profile, stat: Stat, log: (String) -> Unit): Boolean {
        return try {
            val opcodes = Opcodes.forApi(28)
            val dex = DexFileFactory.loadDexFile(src, opcodes)
            val pool = DexPool(opcodes)
            for (cd in dex.classes) {
                val type = cd.type
                if (type.startsWith("Lcom/aicode/feature/loghunter/")) {
                    pool.internClass(cd)
                    continue
                }
                val javaName = javaNameOf(type)
                if (!Matcher.allowClass(cfg, javaName)) {
                    pool.internClass(cd)
                    continue
                }
                stat.classes++
                pool.internClass(WrappedClass(cd, javaName, cfg, stat))
            }
            pool.writeTo(FileDataStore(dst))
            log("${src.name} 处理完成")
            true
        } catch (t: Throwable) {
            log("${src.name} 处理失败：$t")
            false
        }
    }

    private fun javaNameOf(type: String): String =
        type.removePrefix("L").removeSuffix(";").replace('/', '.')

    /** 只重写 getImplementation，其余全部委托给原对象（避免 DexRewriter 的懒加载顺序问题） */
    private class WrappedMethod(
        private val m: Method,
        private val clsName: String,
        private val cfg: Profile,
        private val stat: Stat
    ) : Method by m {
        override fun getImplementation(): MethodImplementation? =
            injectImpl(m.implementation, m, clsName, cfg, stat)
    }

    private class WrappedClass(
        private val cd: ClassDef,
        private val clsName: String,
        private val cfg: Profile,
        private val stat: Stat
    ) : ClassDef by cd {
        override fun getDirectMethods(): Iterable<Method> = wrap(cd.directMethods)
        override fun getVirtualMethods(): Iterable<Method> = wrap(cd.virtualMethods)
        override fun getMethods(): Iterable<Method> = wrap(cd.methods)

        private fun wrap(src: Iterable<Method>): Iterable<Method> =
            src.map { WrappedMethod(it, clsName, cfg, stat) }
    }

    private fun injectImpl(
        impl: MethodImplementation?,
        m: Method,
        clsName: String,
        cfg: Profile,
        stat: Stat
    ): MethodImplementation? {
        if (impl == null) return null
        val name = m.name
        if (name == "<clinit>" && !cfg.hookClinit) return impl
        if (name == "<init>" && !cfg.hookCtor) return impl
        if (!Matcher.allowMethod(cfg, name)) return impl
        // P1-11 修复：「方法体最小指令数」此前只有定义与 UI、hook 侧无任何消费，
        // 用户拖滑块毫无效果。dexlib2 下指令数可精确计算，静态注入路径在此生效；
        // 动态 Hook（Xposed/Pine/Root）拿不到指令数，UI 文案已注明按「方法选择器」等价实现。
        if (cfg.minMethodSize > 0) {
            val insns = impl.instructions.count()
            if (insns < cfg.minMethodSize) {
                stat.skipped++
                return impl
            }
        }

        // 参数（含 this）占用的寄存器槽位
        val isStatic = Modifier.isStatic(m.accessFlags)
        var slots = if (isStatic) 0 else 1
        for (p in m.parameters) {
            slots += if (p.type == "J" || p.type == "D") 2 else 1
        }

        val mut = try {
            MutableMethodImplementation(impl)
        } catch (_: Throwable) {
            return impl
        }
        // 需要 2 个空闲寄存器放类名与方法名
        val canEntryLog = mut.registerCount - slots >= 2
        if (!canEntryLog) {
            stat.skipped++
        } else {
            mut.addInstruction(
                0, BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference(clsName))
            )
            mut.addInstruction(
                1, BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference(name))
            )
            mut.addInstruction(
                2, BuilderInstruction35c(
                    Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0,
                    ImmutableMethodReference(RUNTIME, "enter", listOf(STR, STR), "V")
                )
            )

            var idx = 3
            // Dalvik 约定：参数区在寄存器栈顶（最后 ins_size 个），实例方法的 this
            // 位于最高位；第一个参数对静态/实例方法都在 registerCount - slots。
            // （旧版对实例方法 +1，实际从第二个参数甚至 this 开始记，参数全部错位）
            var reg = mut.registerCount - slots
            var count = 0
            for (p in m.parameters) {
                if (count >= cfg.maxParams) break
                val type = p.type
                val methodName = when {
                    type == "I" || type == "S" || type == "B" -> "enterPI"
                    type == "J" -> "enterPJ"
                    type == "Z" -> "enterPZ"
                    type == "C" -> "enterPC"
                    type == "F" -> "enterPF"
                    type == "D" -> "enterPD"
                    type.startsWith("L") || type.startsWith("[") -> "enterPL"
                    else -> null
                }
                if (methodName != null) {
                    val sig = when (methodName) {
                        "enterPJ" -> "J"
                        "enterPZ" -> "Z"
                        "enterPC" -> "C"
                        "enterPF" -> "F"
                        "enterPD" -> "D"
                        "enterPI" -> "I"
                        else -> "Ljava/lang/Object;"
                    }
                    mut.addInstruction(
                        idx++,
                        BuilderInstruction21c(
                            Opcode.CONST_STRING, 1,
                            ImmutableStringReference("$name#参数${count + 1}")
                        )
                    )
                    mut.addInstruction(
                        idx++,
                        BuilderInstruction35c(
                            Opcode.INVOKE_STATIC, 3, 0, 1, reg, 0, 0,
                            ImmutableMethodReference(RUNTIME, methodName, listOf(STR, STR, sig), "V")
                        )
                    )
                }
                reg += if (type == "J" || type == "D") 2 else 1
                count++
            }
        }

        // MT 管理器式「插桩打印」：调用点 / 字段点插桩（用保留寄存器，与入口记录互不影响）
        val printOk = if (cfg.printRules.any { it.enabled }) {
            injectPrintSites(mut, m, clsName, cfg, stat)
        } else false

        if (!canEntryLog && !printOk) return impl
        stat.methods++
        // printOk 时寄存器扩容 +4（见 PaddedImpl）：新寄存器没有任何原指令引用
        return if (printOk) PaddedImpl(mut, PRINT_EXTRA_REGS) else mut
    }

    // ===== MT 管理器式「插桩打印」：调用点 / 字段点插桩 =====

    /** LogInject 的打印入口（保留寄存器方案见 injectPrintSites 注释） */
    private const val INJECT_PRINT = "Lcom/aicode/feature/loghunter/inject/LogInject;"

    /** 每个方法额外保留的寄存器数：宽值 2 + 标签 1 = 3，留 1 余量 */
    private const val PRINT_EXTRA_REGS = 4

    private val INVOKE_OPS = setOf(
        Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE,
        Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE,
        Opcode.INVOKE_DIRECT, Opcode.INVOKE_DIRECT_RANGE,
        Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE,
        Opcode.INVOKE_SUPER, Opcode.INVOKE_SUPER_RANGE
    )

    private val FIELD_READ_OPS = setOf(
        Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN, Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT,
        Opcode.SGET, Opcode.SGET_WIDE, Opcode.SGET_OBJECT, Opcode.SGET_BOOLEAN, Opcode.SGET_BYTE, Opcode.SGET_CHAR, Opcode.SGET_SHORT
    )

    private val FIELD_WRITE_OPS = setOf(
        Opcode.IPUT, Opcode.IPUT_WIDE, Opcode.IPUT_OBJECT, Opcode.IPUT_BOOLEAN, Opcode.IPUT_BYTE, Opcode.IPUT_CHAR, Opcode.IPUT_SHORT,
        Opcode.SPUT, Opcode.SPUT_WIDE, Opcode.SPUT_OBJECT, Opcode.SPUT_BOOLEAN, Opcode.SPUT_BYTE, Opcode.SPUT_CHAR, Opcode.SPUT_SHORT
    )

    /** 一种可打印值类型 → LogInject 打印方法 / 签名 / 寄存器宽度 / 搬运指令 */
    private class PrintType(
        val method: String,
        val sig: String,
        val width: Int,
        val moveResult: Opcode,
        val moveBack: Opcode
    )

    private fun printTypeOf(type: String): PrintType? = when {
        type.isEmpty() || type == "V" -> null
        type == "J" -> PrintType("printJ", "J", 2, Opcode.MOVE_RESULT_WIDE, Opcode.MOVE_WIDE)
        type == "D" -> PrintType("printD", "D", 2, Opcode.MOVE_RESULT_WIDE, Opcode.MOVE_WIDE)
        type == "F" -> PrintType("printF", "F", 1, Opcode.MOVE_RESULT, Opcode.MOVE)
        type == "Z" -> PrintType("printZ", "Z", 1, Opcode.MOVE_RESULT, Opcode.MOVE)
        else -> PrintType("printL", "Ljava/lang/Object;", 1, Opcode.MOVE_RESULT_OBJECT, Opcode.MOVE_OBJECT)
    }

    /**
     * invoke 指令的实参寄存器列表（含 this；range 指令展开为连续寄存器）。
     * 注意 dexlib2 2.5.2 的 FiveRegisterInstruction 只有 registerC~registerG
     * 五个寄存器槽 + registerCount，没有 registerA/B（A 是计数、B 未使用）。
     */
    private fun invokeArgRegisters(ins: Instruction): List<Int> = when (ins) {
        is FiveRegisterInstruction ->
            listOf(ins.registerC, ins.registerD, ins.registerE, ins.registerF, ins.registerG)
                .take(ins.registerCount)
        is RegisterRangeInstruction -> (0 until ins.registerCount).map { it + ins.startRegister }
        else -> emptyList()
    }

    private fun invokeIsStatic(op: Opcode): Boolean =
        op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE

    private fun invokeKindAllowed(rule: PrintRule, op: Opcode): Boolean = when (op) {
        Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE,
        Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE -> rule.matchVirtual
        Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> rule.matchStatic
        Opcode.INVOKE_DIRECT, Opcode.INVOKE_DIRECT_RANGE,
        Opcode.INVOKE_SUPER, Opcode.INVOKE_SUPER_RANGE -> rule.matchDirect
        else -> false
    }

    private fun printRuleMatches(
        rule: PrintRule, cls: String, name: String, args: String, ret: String
    ): Boolean =
        PrintRules.matchOne(rule.clsPattern, rule.clsRegex, cls) &&
                PrintRules.matchOne(rule.namePattern, rule.nameRegex, name) &&
                PrintRules.matchOne(rule.argsPattern, rule.argsRegex, args) &&
                PrintRules.matchOne(rule.retPattern, rule.retRegex, ret)

    /** 一个待插入的打印点 */
    private class PrintSite(
        /** 在该下标之后插入（-1 = 方法最开头） */
        val afterIndex: Int,
        /** ≥0 = 同时改写该下标的指令（move-result 目标改到保留寄存器） */
        val rewriteIndex: Int = -1,
        val rewriteOpcode: Opcode? = null,
        /** 改写指令的原始目标寄存器（RETURN 模式用，用于回拷） */
        val rewriteOrigTarget: Int = -1,
        /** 值来源：true = 保留寄存器区（宽度 valueWidth）；false = valueRegs 原始寄存器 */
        val fromReserved: Boolean = false,
        val valueWidth: Int = 1,
        val valueRegs: List<Int> = emptyList(),
        val printType: PrintType,
        val tag: String
    )

    /**
     * 在方法体里为匹配的调用点 / 字段点插入打印指令。
     *
     * 寄存器方案（无需存活分析的关键）：把方法的 registerCount **加大 4**，
     * 新寄存器（原 registerCount..+3）没有任何原指令会引用，可在任意程序点
     * 安全当作暂存区；原寄存器只读不写（PARAM/FIELD 模式）或经回拷恢复（RETURN 模式）。
     *
     * RETURN 模式（打印被调方法返回值）：
     *   invoke-xxx {…}, method@BBBB
     *   move-result-object v0            ← 原指令，改写目标到保留区 vB
     *   move-object v0, vB               ← 回拷，恢复原语义
     *   const-string vB1, "tag"
     *   invoke-static {vB1, vB}, LogInject->printL(String,Object)V
     *
     * PARAM 模式（打印实参）：在 invoke 之前打印选中的实参寄存器。
     * FIELD 模式（打印字段读写）：在 iget/sget/iput/sput 之后打印值寄存器。
     *
     * 插入全部按「从后往前」应用：后应用的插入位于更高下标，不影响先插入的低下标位置。
     */
    private fun injectPrintSites(
        mut: MutableMethodImplementation,
        m: Method,
        clsName: String,
        cfg: Profile,
        stat: Stat
    ): Boolean {
        val rules = cfg.printRules.filter { it.enabled }
        if (rules.isEmpty()) return false
        val insns: List<BuilderInstruction> = mut.instructions
        if (insns.isEmpty()) return false

        val sites = ArrayList<PrintSite>()
        val mName = m.name

        for (i in insns.indices) {
            // 静态类型放宽为接口：BuilderInstruction 基类也声明了 final 的 opcode，
            // 若静态类型是 BuilderInstruction，与 ReferenceInstruction 智能cast成交叉类型后
            // .opcode 会解析歧义
            val ins: Instruction = insns[i]
            if (ins !is ReferenceInstruction) continue
            val op = ins.opcode
            when {
                op in INVOKE_OPS -> {
                    val ref = ins.reference as? MethodReference ?: continue
                    val targetCls = javaNameOf(ref.definingClass)
                    val targetArgs = "(${ref.parameterTypes.joinToString("")})"
                    val targetRet = ref.returnType
                    val argRegs = invokeArgRegisters(ins)
                    val isStaticInvoke = invokeIsStatic(op)
                    for (rule in rules) {
                        if (rule.func == PrintRules.FUNC_FIELD) continue
                        if (!invokeKindAllowed(rule, op)) continue
                        if (!printRuleMatches(rule, targetCls, ref.name, targetArgs, targetRet)) continue
                        val siteTag = "$mName→$targetCls#${ref.name}"
                        when (rule.func) {
                            PrintRules.FUNC_RETURN -> {
                                val pt = printTypeOf(targetRet) ?: continue
                                val mr: Instruction = insns.getOrNull(i + 1) ?: continue
                                if (mr !is OneRegisterInstruction) continue
                                if (mr.opcode != pt.moveResult) continue
                                sites.add(
                                    PrintSite(
                                        afterIndex = i + 1,
                                        rewriteIndex = i + 1,
                                        rewriteOpcode = mr.opcode,
                                        rewriteOrigTarget = mr.registerA,
                                        fromReserved = true,
                                        valueWidth = pt.width,
                                        printType = pt,
                                        tag = siteTag
                                    )
                                )
                            }
                            PrintRules.FUNC_PARAM -> {
                                var idx = if (isStaticInvoke) 0 else 1
                                var pIdx = 0
                                for (t in ref.parameterTypes) {
                                    val w = if (t == "J" || t == "D") 2 else 1
                                    if (idx + w <= argRegs.size) {
                                        val wanted = rule.paramIndexes.isEmpty() || rule.paramIndexes.contains(pIdx + 1)
                                        if (wanted) {
                                            // MethodReference.getParameterTypes() 返回 List<? extends CharSequence>
                                            val pt = printTypeOf(t.toString()) ?: continue
                                            sites.add(
                                                PrintSite(
                                                    afterIndex = i - 1,
                                                    valueRegs = argRegs.subList(idx, idx + w).toList(),
                                                    printType = pt,
                                                    tag = "$siteTag(参数${pIdx + 1})"
                                                )
                                            )
                                        }
                                    }
                                    idx += w
                                    pIdx++
                                }
                            }
                        }
                    }
                }
                op in FIELD_READ_OPS || op in FIELD_WRITE_OPS -> {
                    val fref = ins.reference as? FieldReference ?: continue
                    val isWrite = op in FIELD_WRITE_OPS
                    val fieldCls = javaNameOf(fref.definingClass)
                    for (rule in rules) {
                        if (rule.func != PrintRules.FUNC_FIELD) continue
                        if (isWrite && !rule.fieldWrite) continue
                        if (!isWrite && !rule.fieldRead) continue
                        if (!PrintRules.matchOne(rule.clsPattern, rule.clsRegex, fieldCls)) continue
                        if (!PrintRules.matchOne(rule.namePattern, rule.nameRegex, fref.name)) continue
                        val valueReg = (ins as? OneRegisterInstruction)?.registerA ?: continue
                        val pt = printTypeOf(fref.type) ?: continue
                        val w = pt.width
                        sites.add(
                            PrintSite(
                                afterIndex = i,
                                valueRegs = (0 until w).map { valueReg + it },
                                printType = pt,
                                tag = "$mName→$fieldCls#${fref.name}(${if (isWrite) "写" else "读"})"
                            )
                        )
                    }
                }
            }
        }

        if (sites.isEmpty()) return false

        // 保留寄存器（原 registerCount 起 4 个，原指令绝不引用）。
        // MutableMethodImplementation.registerCount 是 final 且无 setter，
        // 因此这里只读基线值，真正的 +4 由调用方返回的 PaddedImpl 包装器呈现给 DexPool。
        val base = mut.registerCount

        // 生成插入指令：afterIndex -> 指令列表（同点多规则保持生成顺序）
        val groups = HashMap<Int, MutableList<BuilderInstruction>>()
        for (s in sites) {
            val tagReg = if (s.fromReserved) base + s.valueWidth else base
            val seq = ArrayList<BuilderInstruction>()
            if (s.rewriteIndex >= 0 && s.rewriteOpcode != null) {
                // 回拷：move vOrig, vBase（恢复原 move-result 的语义）
                seq.add(
                    BuilderInstruction12x(s.printType.moveBack, s.rewriteOrigTarget, base)
                )
            }
            seq.add(
                BuilderInstruction21c(Opcode.CONST_STRING, tagReg, ImmutableStringReference(s.tag))
            )
            val valueRegs = if (s.fromReserved) (0 until s.valueWidth).map { base + it } else s.valueRegs
            seq.add(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    1 + valueRegs.size,
                    tagReg, valueRegs[0], valueRegs.getOrElse(1) { 0 }, 0, 0,
                    ImmutableMethodReference(
                        INJECT_PRINT, s.printType.method,
                        listOf(STR) + s.printType.sig, "V"
                    )
                )
            )
            groups.getOrPut(s.afterIndex) { ArrayList() }.addAll(seq)
        }

        // 从后往前应用：插入（afterIndex + 1 处）与改写（原地）按下标降序进行，
        // 保证先处理的高下标不受后处理的低下标影响。
        // 插入位置集合 {invokeIdx, moveResultIdx+1, fieldIdx+1} 与改写位置
        // {moveResultIdx} 必然两两不相交（同一下标不可能既是 invoke/字段指令
        // 又是 move-result），因此降序逐个应用不会互相踩错位。
        val rewrites = sites.filter { it.rewriteIndex >= 0 && it.rewriteOpcode != null }
            .associateBy { it.rewriteIndex }
        val ops = ArrayList<Pair<Int, Any>>()
        groups.forEach { (after, list) -> ops.add(after to list) }
        rewrites.forEach { (idx, s) ->
            ops.add(idx to BuilderInstruction11x(s.rewriteOpcode!!, base))
        }
        ops.sortByDescending { it.first }

        for ((idx, payload) in ops) {
            when (payload) {
                is List<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    val list = payload as List<BuilderInstruction>
                    // 同一处依次插入：偏移随 k 递增，保证组内指令顺序不变
                    if (idx < 0) {
                        list.forEachIndexed { k, ins -> mut.addInstruction(k, ins) }
                    } else {
                        list.forEachIndexed { k, ins -> mut.addInstruction(idx + 1 + k, ins) }
                    }
                }
                is BuilderInstruction -> mut.replaceInstruction(idx, payload)
            }
        }

        stat.printSites += sites.size
        HookEnv.diag("插桩打印：${clsName}#${m.name} 插入 ${sites.size} 个打印点（保留 ${PRINT_EXTRA_REGS} 寄存器）")
        return true
    }

    /**
     * 把 [MutableMethodImplementation] 的 registerCount 临时加大的包装器。
     *
     * MutableMethodImplementation 的 registerCount 是 final、没有 setter，
     * 而插桩打印需要保留寄存器（原 registerCount..+3）。原指令绝不引用新寄存器，
     * 因此只需在写侧（DexPool 读 getRegisterCount 时）呈现更大的值即可。
     */
    private class PaddedImpl(
        private val base: MutableMethodImplementation,
        private val extra: Int
    ) : MethodImplementation {
        override fun getRegisterCount(): Int = base.registerCount + extra
        override fun getInstructions(): Iterable<Instruction> = base.instructions
        override fun getTryBlocks(): List<TryBlock<out ExceptionHandler>> = base.tryBlocks
        override fun getDebugItems(): Iterable<DebugItem> = base.debugItems
    }

    // ===== 运行时 dex（3.0：精确可达性抽取） =====

    /**
     * 把注入运行时从本 APK 自己的 dex 里抽出来，写成一个独立 dex。
     *
     * S-7 修复：旧版无条件抽取整个 com/loghunter 全包（hook 全包 + common），
     * 把 Xposed 入口（HookEntry 类级别实现 IXposedHookLoadPackage）、Pine、
     * 主程序 UI（androidx）全部拖进注入版——缺类即崩，dex 也臃肿。
     *
     * 现改为从 [ROOT_RUNTIME]（LogInject）出发做类引用图可达性分析：
     * 沿 父类/接口/字段类型/方法签名/方法体指令引用 逐跳展开，
     * 只收录可达的 com.loghunter.* 类，[RUNTIME_BLOCKLIST] 硬排除。
     * 目标：运行时 dex 只含「注入版真正会执行的代码」，零框架级缺类风险。
     *
     * @param extraPrefixes 额外收录的类型前缀，**优先级高于排除清单**——
     *   Root 部署路径靠它把 Pine 与 Hookers 后端加回来（root 注入需要动态 Hook）。
     */
    fun writeRuntimeDex(
        ctx: Context,
        out: File,
        extraPrefixes: List<String> = emptyList(),
        log: (String) -> Unit = {}
    ): Boolean {
        return try {
            val opcodes = Opcodes.forApi(28)
            val own = ctx.applicationInfo.sourceDir
            // 全量类表：type -> ClassDef（本 APK 内所有 dex）
            val all = HashMap<String, ClassDef>()
            ZipFile(own).use { zf ->
                val names = zf.entries().toList().filter { it.name.endsWith(".dex") }.map { it.name }.sorted()
                for (n in names) {
                    val tmp = File(ctx.cacheDir, "own_${n.substringAfterLast('/')}")
                    zf.getInputStream(zf.getEntry(n)).use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    }
                    val df = DexFileFactory.loadDexFile(tmp, opcodes)
                    for (cd in df.classes) all[cd.type] = cd
                    tmp.delete()
                }
            }

            fun wanted(ref: String): Boolean {
                if (!all.containsKey(ref)) return false
                if (extraPrefixes.any { ref.startsWith(it) }) return true
                if (!ref.startsWith("Lcom/aicode/feature/loghunter/")) return false
                return RUNTIME_BLOCKLIST.none { ref.startsWith(it) }
            }

            // BFS：从 LogInject 展开类引用图
            val keep = LinkedHashSet<String>()
            val queue = ArrayDeque<String>()
            if (wanted(ROOT_RUNTIME)) {
                keep.add(ROOT_RUNTIME)
                queue.add(ROOT_RUNTIME)
            }
            while (queue.isNotEmpty()) {
                val t = queue.removeFirstOrNull() ?: break
                val cd = all[t] ?: continue
                collectRefs(cd).forEach { ref ->
                    if (ref.startsWith("Lcom/aicode/feature/loghunter/") || extraPrefixes.any { ref.startsWith(it) }) {
                        if (wanted(ref) && keep.add(ref)) queue.add(ref)
                    }
                }
            }

            if (keep.isEmpty()) {
                log("没找到可注入的运行时类")
                return false
            }
            val pool = DexPool(opcodes)
            keep.forEach { pool.internClass(all[it]!!) }
            pool.writeTo(FileDataStore(out))
            log("运行时类 ${keep.size} 个已写入新 dex（精确可达性抽取${if (extraPrefixes.isNotEmpty()) "，含扩展前缀 ${extraPrefixes.joinToString("、")}" else ""}）")
            true
        } catch (t: Throwable) {
            log("抽取运行时失败：$t")
            false
        }
    }

    /** 收集一个类直接引用的所有类型（父类/接口/字段/方法签名/方法体指令） */
    private fun collectRefs(cd: ClassDef): Set<String> {
        val refs = HashSet<String>()
        cd.superclass?.let { refs.add(it) }
        cd.interfaces.forEach { refs.add(it) }
        cd.fields.forEach { f ->
            refs.add(f.type)
        }
        cd.methods.forEach { m ->
            refs.add(m.returnType)
            m.parameters.forEach { refs.add(it.type) }
            m.implementation?.let { impl ->
                impl.instructions.forEach { ins ->
                    referenceTypeOf(ins)?.let { refs.add(it) }
                }
            }
        }
        return refs.filter { it.isNotBlank() }.toSet()
    }

    /** 指令引用到的类型（TypeReference 本身 / Method、Field 的声明类） */
    private fun referenceTypeOf(ins: Instruction): String? {
        if (ins !is ReferenceInstruction) return null
        return when (val r: Reference = ins.reference) {
            is TypeReference -> r.type
            is MethodReference -> r.definingClass
            is FieldReference -> r.definingClass
            else -> null
        }
    }

    // ===== 打包 =====

    private fun pack(src: String, replaced: Map<String, File>, runtime: File?, out: File) {
        ZipFile(src).use { zf ->
            ZipOutputStream(FileOutputStream(out)).use { zos ->
                zf.entries().toList().forEach { e ->
                    val name = e.name
                    // 丢掉原签名
                    if (name.startsWith("META-INF/") &&
                        (name.endsWith(".MF") || name.endsWith(".SF") ||
                                name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC"))
                    ) return@forEach

                    val repl = replaced[name]
                    if (repl != null) {
                        putFile(zos, name, repl)
                        return@forEach
                    }
                    val ne = ZipEntry(name)
                    if (e.method == ZipEntry.STORED) {
                        ne.method = ZipEntry.STORED
                        ne.size = e.size
                        ne.crc = e.crc
                    } else {
                        ne.method = ZipEntry.DEFLATED
                    }
                    zos.putNextEntry(ne)
                    zf.getInputStream(e).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
                if (runtime != null) {
                    var i = 2
                    var name = "classes$i.dex"
                    while (zf.getEntry(name) != null) {
                        i++
                        name = "classes$i.dex"
                    }
                    putFile(zos, name, runtime)
                }
            }
        }
    }

    private fun putFile(zos: ZipOutputStream, name: String, file: File) {
        val e = ZipEntry(name)
        e.method = ZipEntry.DEFLATED
        zos.putNextEntry(e)
        file.inputStream().use { it.copyTo(zos) }
        zos.closeEntry()
    }

    // ===== 签名（3.0：本机生成的密钥，不再使用打包进 APK 的固定密钥） =====

    private fun sign(ctx: Context, input: File, output: File, log: (String) -> Unit): Boolean {
        return try {
            val (key, chain) = SelfSignedCert.ensure(ctx.filesDir)
            val signerConfig = com.android.apksig.ApkSigner.SignerConfig
                .Builder("日志猎手注入版", key, chain).build()
            com.android.apksig.ApkSigner.Builder(listOf(signerConfig))
                .setInputApk(input)
                .setOutputApk(output)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setMinSdkVersion(24)
                .build()
                .sign()
            log("已用本机生成的签名密钥完成 v1+v2 签名（密钥仅存于本机，不随 APK 分发）")
            true
        } catch (t: Throwable) {
            log("签名失败：$t")
            false
        }
    }
}
