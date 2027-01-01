package com.aicode.feature.smali.domain.axml

import com.aicode.feature.smali.domain.AxmlPatchRequest
import com.aicode.feature.smali.domain.SmaliPatchException
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 解析结果：要改写的字符串池索引及其定位元信息。 */
data class AxmlEditTarget(
    val stringIndex: Int,
    val slot: AxmlSlot,
    /** 同一字符串索引被多少个可编辑落点引用（池去重导致一次替换影响多处）。 */
    val sharedUsageCount: Int,
    val warnings: List<String>
)

/**
 * 按“唯一 oldValue”或“节点路径 + 属性名/索引/文本索引/字符串索引”定位唯一可编辑落点。
 * 任何无法唯一确定的情况都抛带机器可读 details 的 [SmaliPatchException]。
 */
object AxmlTargetResolver {

    fun resolve(doc: AxmlDocument, req: AxmlPatchRequest): AxmlEditTarget {
        val hasLocator = !req.nodePath.isNullOrBlank() ||
            !req.attrName.isNullOrBlank() || req.attrIndex != null ||
            req.textIndex != null || req.stringIndex != null

        val targetSlot: AxmlSlot = if (req.stringIndex != null) {
            resolveByStringIndex(doc, req.stringIndex)
        } else if (!req.nodePath.isNullOrBlank() || req.attrName != null ||
            req.attrIndex != null || req.textIndex != null
        ) {
            resolveByLocator(doc, req)
        } else {
            resolveByValue(doc, req.oldValue)
        }

        // 若同时给了 oldValue，做一致性校验。
        if (!req.oldValue.isNullOrEmpty() && targetSlot.value != req.oldValue) {
            throw SmaliPatchException(
                AxmlErrorCode.NO_MATCH,
                "定位到的字符串当前值与 oldValue 不一致，已中止。",
                mapOf(
                    "nodePath" to targetSlot.nodePath,
                    "stringIndex" to targetSlot.stringIndex.toString(),
                    "expected" to req.oldValue,
                    "actual" to targetSlot.value
                )
            )
        }

        val shared = doc.slots.count { it.stringIndex == targetSlot.stringIndex }
        val warnings = ArrayList<String>()
        if (shared > 1) {
            warnings += "字符串索引 ${targetSlot.stringIndex} 被 $shared 个属性/文本共用" +
                "（字符串池去重），本次替换会同时更新这些引用；如需只改一处，" +
                "当前字符串池结构不支持拆分为新索引（新增字符串不被允许）。"
        }
        return AxmlEditTarget(targetSlot.stringIndex, targetSlot, shared, warnings)
    }

    private fun resolveByStringIndex(doc: AxmlDocument, index: Int): AxmlSlot {
        doc.slots.firstOrNull { it.stringIndex == index }?.let { return it }
        val reason = when {
            index in doc.structuralIndices -> "structural_string"
            index < 0 || index >= doc.stringCount -> "string_index_out_of_range"
            else -> "non_string_typed_value"
        }
        val code = if (reason == "string_index_out_of_range") {
            AxmlErrorCode.NO_MATCH
        } else {
            AxmlErrorCode.NOT_SUPPORTED
        }
        throw SmaliPatchException(
            code,
            "字符串索引 $index 不可作为属性/文本值编辑（$reason）。",
            mapOf(
                "stringIndex" to index.toString(),
                "reason" to reason,
                "stringCount" to doc.stringCount.toString()
            )
        )
    }

    private fun resolveByLocator(doc: AxmlDocument, req: AxmlPatchRequest): AxmlSlot {
        // 文本索引模式：可只给 nodePath + textIndex，或全局 textIndex 配合路径。
        if (req.textIndex != null && req.attrName == null && req.attrIndex == null) {
            val node = req.nodePath?.let { findUniqueNode(doc, it) }
            val text = when {
                node != null -> node.texts.firstOrNull { it.textIndex == req.textIndex }
                else -> doc.nodes.firstNotNullOfOrNull { n ->
                    n.texts.firstOrNull { it.textIndex == req.textIndex }
                }
            }
            if (text == null) {
                throw SmaliPatchException(
                    AxmlErrorCode.NODE_NOT_FOUND,
                    "未找到文本段 textIndex=${req.textIndex}（节点：${req.nodePath ?: "全局"}）。",
                    mapOf("textIndex" to req.textIndex.toString(), "nodePath" to (req.nodePath ?: ""))
                )
            }
            return slotForText(doc, node?.path ?: text.let { findNodePathOfText(doc, it.textIndex) }, text)
        }

        val node = if (!req.nodePath.isNullOrBlank()) {
            findUniqueNode(doc, req.nodePath)
        } else {
            // 仅给属性名时，在整棵树里找；多处则歧义。
            val matches = doc.nodes.flatMap { n ->
                n.attributes
                    .filter { attr -> attr.name == req.attrName }
                    .map { attr -> n to attr }
            }
            when {
                matches.isEmpty() -> throw attributeNotFound(req, null)
                matches.size > 1 -> throw ambiguousAttribute(req, matches)
                else -> {
                    val (n, a) = matches.first()
                    return slotForAttribute(doc, n, a)
                }
            }
        }

        val attr = when {
            req.attrIndex != null ->
                node.attributes.firstOrNull { it.attrIndex == req.attrIndex }
                    ?: throw attributeNotFound(req, node)
            !req.attrName.isNullOrBlank() -> {
                val byName = node.attributes.filter { it.name == req.attrName }
                when {
                    byName.isEmpty() -> throw attributeNotFound(req, node)
                    byName.size > 1 -> throw SmaliPatchException(
                        AxmlErrorCode.AMBIGUOUS_MATCH,
                        "节点 ${node.path} 上属性名 ${req.attrName} 匹配到多个属性，请改用 attrIndex 定位。",
                        mapOf(
                            "nodePath" to node.path,
                            "attrName" to req.attrName,
                            "candidates" to candidateJson(
                                byName.map { attrCandidate(node.path, it) }
                            )
                        )
                    )
                    else -> byName.first()
                }
            }
            else -> throw SmaliPatchException(
                AxmlErrorCode.BAD_ARGS,
                "定位属性需要 attrName 或 attrIndex；修改文本请使用 textIndex。",
                mapOf("nodePath" to node.path)
            )
        }
        return slotForAttribute(doc, node, attr)
    }

    private fun findUniqueNode(doc: AxmlDocument, path: String): AxmlNode {
        val exact = doc.nodes.filter { it.path == path.trim().trimEnd('/') }
        if (exact.size == 1) return exact.first()
        if (exact.size > 1) {
            throw SmaliPatchException(
                AxmlErrorCode.AMBIGUOUS_MATCH,
                "节点路径 $path 匹配到多个节点，请使用带序号的规范路径（如 manifest/application/activity[1]）。",
                mapOf("nodePath" to path, "candidates" to candidateJson(exact.map { nodeCandidate(it) }))
            )
        }
        // 容错：忽略 [n] 序号后唯一。
        val strip = Regex("\\[\\d+\\]$")
        val wanted = path.trim().trimEnd('/').split('/').joinToString("/") { strip.replace(it, "") }
        val fuzzy = doc.nodes.filter { n ->
            n.path.split('/').joinToString("/") { strip.replace(it, "") } == wanted
        }
        if (fuzzy.size == 1) return fuzzy.first()
        if (fuzzy.size > 1) {
            throw SmaliPatchException(
                AxmlErrorCode.AMBIGUOUS_MATCH,
                "节点路径 $path 忽略序号后仍匹配多个节点，请使用带 [n] 的规范路径。",
                mapOf("nodePath" to path, "candidates" to candidateJson(fuzzy.map { nodeCandidate(it) }))
            )
        }
        throw SmaliPatchException(
            AxmlErrorCode.NODE_NOT_FOUND,
            "未找到节点路径：$path。请先用 inspect 获取规范 path（形如 manifest/application/activity[1]）。",
            mapOf("nodePath" to path)
        )
    }

    private fun slotForAttribute(doc: AxmlDocument, node: AxmlNode, attr: AxmlAttribute): AxmlSlot {
        val slot = doc.slots.firstOrNull {
            it.nodePath == node.path && it.kind == "attribute" && it.attrIndex == attr.attrIndex
        }
        if (slot != null) return slot
        // 非可编辑属性（整数/布尔/引用/结构串）。
        val reason = attr.blockedReason ?: "non_string_typed_value"
        throw SmaliPatchException(
            AxmlErrorCode.NOT_SUPPORTED,
            "属性 ${attr.name}（${node.path}）不是可编辑字符串值：$reason。" +
                "整数/布尔/引用类型、元素名/属性名/命名空间不允许修改。",
            mapOf(
                "nodePath" to node.path,
                "attrName" to (attr.name ?: ""),
                "attrIndex" to attr.attrIndex.toString(),
                "stringIndex" to (attr.stringIndex?.toString() ?: ""),
                "valueType" to attr.valueType.toString(),
                "reason" to reason
            )
        )
    }

    private fun slotForText(doc: AxmlDocument, nodePath: String, text: AxmlText): AxmlSlot {
        val slot = doc.slots.firstOrNull {
            it.nodePath == nodePath && it.kind == "text" && it.textIndex == text.textIndex
        }
        if (slot != null) return slot
        throw SmaliPatchException(
            AxmlErrorCode.NOT_SUPPORTED,
            "文本段 textIndex=${text.textIndex} 不可编辑（结构字符串）。",
            mapOf("nodePath" to nodePath, "textIndex" to text.textIndex.toString(), "reason" to "structural_string")
        )
    }

    private fun findNodePathOfText(doc: AxmlDocument, textIndex: Int): String =
        doc.nodes.firstOrNull { n -> n.texts.any { it.textIndex == textIndex } }?.path.orEmpty()

    private fun resolveByValue(doc: AxmlDocument, oldValue: String?): AxmlSlot {
        if (oldValue.isNullOrEmpty()) {
            throw SmaliPatchException(
                AxmlErrorCode.BAD_ARGS,
                "唯一替换模式必须提供 oldValue（非空）；空字符串替换请使用 nodePath+attrName 定位。"
            )
        }
        val editable = doc.slots.filter { it.value == oldValue }
        if (editable.size == 1) return editable.first()
        if (editable.size > 1) {
            throw SmaliPatchException(
                AxmlErrorCode.AMBIGUOUS_MATCH,
                "oldValue 在多处匹配到 ${editable.size} 个可编辑字符串值，定位信息不足；" +
                    "请补充 nodePath/attrName/attrIndex 或直接使用 stringIndex 精确定位。",
                mapOf("oldValue" to oldValue, "candidates" to candidateJson(editable.map { slotCandidate(it) }))
            )
        }
        // 0 个可编辑匹配：检查是否命中被禁止的类型/结构串，给出 NOT_SUPPORTED。
        val blocked = doc.nodes.flatMap { n ->
            n.attributes.filter { a ->
                !a.editable && (a.rawValue == oldValue ||
                    (a.stringIndex != null && doc.pool.strings.getOrNull(a.stringIndex) == oldValue))
            }.map { n to it }
        }
        if (blocked.isNotEmpty()) {
            val (n, a) = blocked.first()
            throw SmaliPatchException(
                AxmlErrorCode.NOT_SUPPORTED,
                "匹配到的是不可编辑属性（${a.name}，类型 ${a.valueType}，原因 ${a.blockedReason}）；" +
                    "本期仅允许修改字符串类型属性/文本的已有值。",
                mapOf(
                    "oldValue" to oldValue,
                    "nodePath" to n.path,
                    "attrName" to (a.name ?: ""),
                    "valueType" to a.valueType.toString(),
                    "reason" to (a.blockedReason ?: "non_string_typed_value")
                )
            )
        }
        throw SmaliPatchException(
            AxmlErrorCode.NO_MATCH,
            "没有可编辑的字符串值匹配 oldValue。请先用 inspect 确认属性/文本的精确当前值。",
            mapOf("oldValue" to oldValue)
        )
    }

    private fun attributeNotFound(req: AxmlPatchRequest, node: AxmlNode?): SmaliPatchException =
        SmaliPatchException(
            AxmlErrorCode.ATTRIBUTE_NOT_FOUND,
            "在节点 ${node?.path ?: req.nodePath} 上未找到属性 ${req.attrName}。",
            mapOf(
                "nodePath" to (node?.path ?: req.nodePath.orEmpty()),
                "attrName" to req.attrName.orEmpty(),
                "availableAttributes" to (node?.attributes?.mapNotNull { it.name }?.joinToString(",") ?: "")
            )
        )

    private fun ambiguousAttribute(
        req: AxmlPatchRequest,
        matches: List<Pair<AxmlNode, AxmlAttribute>>
    ): SmaliPatchException =
        SmaliPatchException(
            AxmlErrorCode.AMBIGUOUS_MATCH,
            "属性名 ${req.attrName} 在多个节点出现，请补充 nodePath 或 attrIndex 定位。",
            mapOf(
                "attrName" to req.attrName.orEmpty(),
                "candidates" to candidateJson(matches.map { (n, a) -> attrCandidate(n.path, a) })
            )
        )

    private fun nodeCandidate(n: AxmlNode): Map<String, String> = mapOf(
        "nodePath" to n.path,
        "tag" to n.tag,
        "nodeIndex" to n.nodeIndex.toString()
    )

    private fun attrCandidate(path: String, a: AxmlAttribute): Map<String, String> = mapOf(
        "nodePath" to path,
        "attrName" to (a.name ?: ""),
        "attrIndex" to a.attrIndex.toString(),
        "stringIndex" to (a.stringIndex?.toString() ?: ""),
        "value" to (a.rawValue ?: "")
    )

    private fun slotCandidate(s: AxmlSlot): Map<String, String> = mapOf(
        "nodePath" to s.nodePath,
        "kind" to s.kind,
        "attrName" to (s.attrName ?: ""),
        "attrIndex" to (s.attrIndex?.toString() ?: ""),
        "textIndex" to (s.textIndex?.toString() ?: ""),
        "stringIndex" to s.stringIndex.toString(),
        "value" to s.value
    )

    private fun candidateJson(items: List<Map<String, String>>): String =
        buildJsonArray {
            items.forEach { m ->
                add(buildJsonObject { m.forEach { (k, v) -> put(k, v) } })
            }
        }.toString()
}
