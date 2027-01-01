package com.aicode.feature.smali.domain

/**
 * smali 文本级编辑：唯一精确文本替换、方法整体替换。
 *
 * 只做基于文本的定位与拼接；语法合法性最终由 smali 汇编器兜底，
 * 但这里会先拒绝明显不成对的 `.method`/`.end method` 输入。
 */
object SmaliTextEditor {

    /** 一个方法块在原文中的字符区间（含 `.method` 行首到 `.end method` 行尾，不含其后换行）。 */
    data class MethodBlock(
        val start: Int,
        val end: Int,
        val headerLine: String,
        val name: String,
        val signature: String
    )

    private val HEADER = Regex("(?m)^[ \\t]*\\.method\\b.*$")
    private val END = Regex("(?m)^[ \\t]*\\.end method\\s*$")
    // 方法引用 token：name(参数)返回类型；返回类型可以是 Lcom/Foo;、[I、[[L…; 等，
    // 因此 ')' 之后直接取剩余非空白字符，而不是枚举基本类型。
    private val METHOD_REF = Regex("""([^\s()]+)(\([^)]*\)\S+)""")

    /** 统计 [old] 在 [text] 中的非重叠出现次数（字面量，不做正则）。 */
    fun countOccurrences(text: String, old: String): Int {
        if (old.isEmpty()) return 0
        var count = 0
        var idx = text.indexOf(old)
        while (idx >= 0) {
            count++
            idx = text.indexOf(old, idx + old.length)
        }
        return count
    }

    /** 唯一精确替换；0 次 [SmaliErrorCode.NO_MATCH]，多次 [SmaliErrorCode.AMBIGUOUS_MATCH]。 */
    fun replaceUnique(text: String, oldText: String, newText: String, className: String): String {
        require(oldText.isNotEmpty()) { "oldText 不能为空" }
        val count = countOccurrences(text, oldText)
        when {
            count == 0 -> throw SmaliPatchException(
                SmaliErrorCode.NO_MATCH,
                "oldText 在 $className 的 smali 中没有精确匹配（0 次）。",
                mapOf("className" to className, "matchCount" to "0")
            )
            count > 1 -> throw SmaliPatchException(
                SmaliErrorCode.AMBIGUOUS_MATCH,
                "oldText 在 $className 中匹配到 $count 处，要求唯一匹配；请补充更多上下文。",
                mapOf("className" to className, "matchCount" to count.toString())
            )
        }
        val idx = text.indexOf(oldText)
        return text.substring(0, idx) + newText + text.substring(idx + oldText.length)
    }

    /** 解析全部 `.method ... .end method` 块（按出现顺序，区间不重叠）。 */
    fun parseMethodBlocks(text: String): List<MethodBlock> {
        val blocks = ArrayList<MethodBlock>()
        var searchFrom = 0
        while (true) {
            val header = HEADER.find(text, searchFrom) ?: break
            val headerLine = header.value
            val end = END.find(text, header.range.last + 1) ?: break
            val parsed = parseHeader(headerLine)
            blocks.add(
                MethodBlock(
                    start = header.range.first,
                    end = end.range.last,
                    headerLine = headerLine.trim(),
                    name = parsed.first,
                    signature = parsed.second
                )
            )
            searchFrom = end.range.last + 1
        }
        return blocks
    }

    /** 从 `.method public foo(I)V` 这样的头行解析 (name, signature)。 */
    fun parseHeader(headerLine: String): Pair<String, String> {
        val afterMethod = headerLine.trim().removePrefix(".method").trim()
        val ref = afterMethod.substringAfterLast(' ')
        val m = METHOD_REF.find(ref)
            ?: throw SmaliPatchException(
                SmaliErrorCode.BAD_SMALI,
                "无法解析方法头：$headerLine"
            )
        return m.groupValues[1] to m.groupValues[2]
    }

    /**
     * 方法整体替换。
     *
     * @param methodName 方法名；必填
     * @param signature 可选完整描述符，如 `(I)V`；提供后必须精确匹配
     * @param newMethod 用户给的完整方法：可含 `.method ... .end method`，也可只给方法体
     */
    /** 按方法名（+可选签名）从已解析块中选择唯一目标；失败抛 METHOD_NOT_FOUND/AMBIGUOUS_METHOD。 */
    fun selectBlock(
        text: String,
        methodName: String?,
        signature: String?,
        className: String
    ): MethodBlock {
        val name = methodName?.trim().orEmpty()
        if (name.isEmpty()) {
            throw SmaliPatchException(SmaliErrorCode.BAD_ARGS, "必须提供 methodName")
        }
        val blocks = parseMethodBlocks(text)
        val nameMatches = blocks.filter { it.name == name }
        if (nameMatches.isEmpty()) {
            throw SmaliPatchException(
                SmaliErrorCode.METHOD_NOT_FOUND,
                "类 $className 中不存在方法 $name。",
                mapOf("className" to className, "methodName" to name)
            )
        }
        val wantedSig = normalizeSignature(signature)
        return if (wantedSig != null) {
            val exact = nameMatches.filter { it.signature == wantedSig }
            when {
                exact.isEmpty() -> throw SmaliPatchException(
                    SmaliErrorCode.METHOD_NOT_FOUND,
                    "类 $className 中存在 $name 但没有签名 $wantedSig；可用签名：${nameMatches.joinToString { it.signature }}",
                    mapOf(
                        "className" to className,
                        "methodName" to name,
                        "wantedSignature" to wantedSig,
                        "availableSignatures" to nameMatches.joinToString(",") { it.signature }
                    )
                )
                exact.size > 1 -> throw SmaliPatchException(
                    SmaliErrorCode.AMBIGUOUS_METHOD,
                    "签名 $wantedSig 匹配到多个方法块，异常的 smali 结构。",
                    mapOf("className" to className, "methodName" to name)
                )
                else -> exact.first()
            }
        } else {
            if (nameMatches.size > 1) {
                throw SmaliPatchException(
                    SmaliErrorCode.AMBIGUOUS_METHOD,
                    "方法 $name 在 $className 中有 ${nameMatches.size} 个重载，必须提供 methodSignature 消歧：${
                        nameMatches.joinToString(",") { it.signature }
                    }",
                    mapOf(
                        "className" to className,
                        "methodName" to name,
                        "availableSignatures" to nameMatches.joinToString(",") { it.signature }
                    )
                )
            }
            nameMatches.first()
        }
    }

    fun replaceMethod(
        text: String,
        methodName: String?,
        signature: String?,
        newMethod: String,
        className: String
    ): Pair<String, MethodBlock> {
        val chosen = selectBlock(text, methodName, signature, className)
        val replacement = buildReplacement(chosen.headerLine, newMethod)
        val result = text.substring(0, chosen.start) + replacement + text.substring(chosen.end + 1)
        return result to chosen
    }

    /**
     * 构造替换文本：
     * - 用户已写 `.method` 头：整体使用，但必须有配对 `.end method`；
     * - 只给方法体：用原方法头包裹，并容忍用户多写的 `.end method`。
     */
    fun buildReplacement(originalHeaderLine: String, userInput: String): String {
        val body = userInput.trim()
        if (body.isEmpty()) {
            throw SmaliPatchException(SmaliErrorCode.BAD_SMALI, "新方法内容为空")
        }
        return if (body.contains(Regex("(?m)^[ \\t]*\\.method\\b"))) {
            val hasEnd = body.contains(Regex("(?m)^[ \\t]*\\.end method\\s*$"))
            if (!hasEnd) {
                throw SmaliPatchException(
                    SmaliErrorCode.BAD_SMALI,
                    "提供的完整方法缺少 `.end method`，无法替换。"
                )
            }
            body
        } else {
            val withoutTrailingEnd = body.replace(Regex("(?m)^[ \\t]*\\.end method\\s*$\\n?"), "").trimEnd()
            "$originalHeaderLine\n$withoutTrailingEnd\n.end method"
        }
    }

    /** 归一化方法签名：去空白；允许用户省略参数括号外的空白。 */
    fun normalizeSignature(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val compact = s.replace(Regex("\\s+"), "")
        // 容错：用户只传了返回类型（如 V）时不构成完整签名，忽略并要求用方法名消歧。
        if (!compact.startsWith("(") || !compact.contains(")")) {
            throw SmaliPatchException(
                SmaliErrorCode.BAD_ARGS,
                "methodSignature 必须是完整描述符，例如 (I)V 或 [Ljava/lang/String;[I；收到：$raw"
            )
        }
        return compact
    }
}
