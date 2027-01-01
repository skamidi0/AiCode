package com.aicode.feature.smali.domain.axml

import com.aicode.feature.smali.domain.SmaliPatchException

/**
 * 二进制 AXML 的只读结构模型（节点/属性/文本/字符串索引）。
 *
 * 解析过程只做边界校验与建模，不修改字节；写回由 [AxmlBinaryEditor] 以
 * “字符串池手术”完成，节点结构、属性顺序、资源 ID 全部保持不变。
 */
data class AxmlAttribute(
    val attrIndex: Int,
    val name: String?,
    val nameIndex: Int,
    val namespaceUri: String?,
    val namespaceIndex: Int,
    val prefix: String?,
    val rawValue: String?,
    val rawIndex: Int,
    val valueType: Int,
    val data: Int,
    /** 字符串类型属性的字符串池索引；非字符串类型为 null。 */
    val stringIndex: Int?,
    /** 是否允许作为值编辑目标（字符串类型且不是名称/命名空间/资源映射字符串）。 */
    val editable: Boolean,
    /** 不可编辑的机器可读原因（[AxmlErrorCode.NOT_SUPPORTED] 的 reason）。 */
    val blockedReason: String?
)

data class AxmlText(
    val textIndex: Int,
    val value: String,
    val stringIndex: Int,
    val editable: Boolean
)

data class AxmlNode(
    val nodeIndex: Int,
    val path: String,
    val tag: String,
    val nameIndex: Int,
    val namespaceUri: String?,
    val depth: Int,
    val attributes: List<AxmlAttribute>,
    val texts: List<AxmlText>
)

/** 一个可定位的字符串值落点（属性值或文本）。 */
data class AxmlSlot(
    val stringIndex: Int,
    val nodePath: String,
    val nodeIndex: Int,
    val kind: String, // attribute | text
    val attrIndex: Int?,
    val attrName: String?,
    val attrNamespace: String?,
    val textIndex: Int?,
    val value: String
)

class AxmlDocument(
    val entryName: String,
    val pool: AxmlStringPool,
    val resourceMapCount: Int,
    val nodes: List<AxmlNode>,
    val slots: List<AxmlSlot>,
    val structuralIndices: Set<Int>,
    val fileBytes: ByteArray,
    val poolEnd: Int
) {
    val stringCount: Int get() = pool.stringCount

    fun findNode(path: String): AxmlNode? {
        val normalized = path.trim().trimEnd('/')
        nodes.firstOrNull { it.path == normalized }?.let { return it }
        // 兼容省略同名序号的写法：仅当去序号后唯一时接受。
        val stripIndex = Regex("\\[\\d+\\]$")
        val prefix = normalized.split('/').joinToString("/") { segment ->
            stripIndex.replace(segment, "")
        }
        val candidates = nodes.filter { n ->
            val nPrefix = n.path.split('/').joinToString("/") { stripIndex.replace(it, "") }
            nPrefix == prefix
        }
        return when {
            candidates.size == 1 -> candidates.first()
            else -> null
        }
    }

    companion object {
        // chunk types（AOSP ResChunk_header / ResXMLTree_*）
        const val RES_XML_TYPE = 0x0003
        const val RES_STRING_POOL_TYPE = 0x0001
        const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
        const val RES_XML_START_NAMESPACE_TYPE = 0x0100
        const val RES_XML_END_NAMESPACE_TYPE = 0x0101
        const val RES_XML_START_ELEMENT_TYPE = 0x0102
        const val RES_XML_END_ELEMENT_TYPE = 0x0103
        const val RES_XML_CDATA_TYPE = 0x0104

        const val TYPE_STRING = 0x03
        const val TYPE_REFERENCE = 0x01
        const val TYPE_INT_DEC = 0x10
        const val TYPE_INT_HEX = 0x11
        const val TYPE_INT_BOOLEAN = 0x12

        private const val NO_INDEX = -1

        fun parse(entryName: String, bytes: ByteArray): AxmlDocument {
            if (bytes.size < 8) {
                throw SmaliPatchException(
                    AxmlErrorCode.AXML_NOT_BINARY,
                    "条目 $entryName 长度不足 8 字节，不是二进制 AXML。"
                )
            }
            val topType = u16(bytes, 0)
            val topHeader = u16(bytes, 2)
            val topSize = u32(bytes, 4)
            if (topType != RES_XML_TYPE || topHeader != 8) {
                throw SmaliPatchException(
                    AxmlErrorCode.AXML_NOT_BINARY,
                    "条目 $entryName 缺少二进制 AXML 魔数（type=0x${"%04x".format(topType)}）；纯文本 XML 不支持。"
                )
            }
            if (topSize != bytes.size) {
                throw SmaliPatchException(
                    AxmlErrorCode.AXML_CORRUPT,
                    "顶层 chunk size=$topSize 与实际长度 ${bytes.size} 不一致，文件可能被截断。"
                )
            }

            val pool = AxmlStringPool.parse(bytes, 8)
            val structural = HashSet<Int>()

            // resource map（紧跟字符串池）
            var cursor = pool.chunkStart + pool.chunkSize
            var resourceMapCount = 0
            if (cursor + 8 <= bytes.size) {
                val rmType = u16(bytes, cursor)
                val rmSize = u32(bytes, cursor + 4)
                if (rmType == RES_XML_RESOURCE_MAP_TYPE) {
                    if (rmSize < 8 || cursor + rmSize > bytes.size) {
                        throw corrupt("resource map chunk 越界")
                    }
                    resourceMapCount = (rmSize - 8) / 4
                    for (i in 0 until resourceMapCount) structural.add(i)
                    cursor += rmSize
                }
            }

            val namespaceToPrefix = HashMap<String, String>()
            val nodes = ArrayList<AxmlNode>()
            val slots = ArrayList<AxmlSlot>()
            val pathStack = ArrayDeque<String>()
            val siblingCounters = HashMap<String, Int>()
            var nodeIndex = 0

            while (cursor + 8 <= bytes.size) {
                val type = u16(bytes, cursor)
                val headerSize = u16(bytes, cursor + 2)
                val chunkSize = u32(bytes, cursor + 4)
                if (chunkSize < 8 || cursor + chunkSize > bytes.size) {
                    throw corrupt("XML chunk(type=0x${"%04x".format(type)}) 长度越界或被截断")
                }
                when (type) {
                    RES_XML_START_NAMESPACE_TYPE -> {
                        requireHeader(headerSize, 16, "START_NAMESPACE")
                        val uriIdx = s32(bytes, cursor + 16)
                        val prefixIdx = s32(bytes, cursor + 20)
                        if (uriIdx >= 0) structural.add(uriIdx)
                        if (prefixIdx >= 0) structural.add(prefixIdx)
                        val uri = pool.strings.getOrNull(uriIdx)
                        val prefix = pool.strings.getOrNull(prefixIdx)
                        if (uri != null && prefix != null) namespaceToPrefix[uri] = prefix
                    }
                    RES_XML_END_NAMESPACE_TYPE -> {
                        requireHeader(headerSize, 16, "END_NAMESPACE")
                        structural.add(s32(bytes, cursor + 16))
                        structural.add(s32(bytes, cursor + 20))
                    }
                    RES_XML_START_ELEMENT_TYPE -> {
                        requireHeader(headerSize, 16, "START_ELEMENT")
                        val nsIdx = s32(bytes, cursor + 16)
                        val nameIdx = s32(bytes, cursor + 20)
                        if (nsIdx >= 0) structural.add(nsIdx)
                        if (nameIdx < 0 || nameIdx >= pool.stringCount) {
                            throw corrupt("START_ELEMENT 缺少元素名")
                        }
                        val tag = pool.strings[nameIdx]
                        val parentPath = pathStack.lastOrNull().orEmpty()
                        val counterKey = "$parentPath\u0000$tag"
                        val occurrence = (siblingCounters[counterKey] ?: 0) + 1
                        siblingCounters[counterKey] = occurrence
                        val path = if (parentPath.isEmpty()) {
                            "$tag[$occurrence]"
                        } else {
                            "$parentPath/$tag[$occurrence]"
                        }
                        pathStack.addLast(path)

                        val attrStart = u16(bytes, cursor + 24)
                        val attrSize = u16(bytes, cursor + 26)
                        val attrCount = u16(bytes, cursor + 28)
                        if (attrSize < 20 || attrStart < 16) {
                            throw corrupt("属性记录尺寸非法 attrSize=$attrSize attrStart=$attrStart")
                        }
                        val attrs = ArrayList<AxmlAttribute>(attrCount)
                        for (i in 0 until attrCount) {
                            val ap = cursor + 16 + attrStart + i * attrSize
                            if (ap + 20 > cursor + chunkSize) {
                                throw corrupt("第 $i 个属性记录越界")
                            }
                            val aNs = s32(bytes, ap)
                            val aName = s32(bytes, ap + 4)
                            val aRaw = s32(bytes, ap + 8)
                            val dataType = bytes[ap + 15].toInt() and 0xff
                            val data = u32(bytes, ap + 16)
                            if (aNs >= 0) structural.add(aNs)
                            if (aName >= 0) structural.add(aName)

                            val nsUri = pool.strings.getOrNull(aNs)
                            val name = pool.strings.getOrNull(aName)
                            val raw = pool.strings.getOrNull(aRaw)
                            val stringIndex = if (dataType == TYPE_STRING && data in 0 until pool.stringCount) {
                                data
                            } else if (aRaw in 0 until pool.stringCount) {
                                aRaw
                            } else {
                                null
                            }
                            val blocked = when {
                                stringIndex == null -> "non_string_typed_value"
                                stringIndex in structural -> "structural_string"
                                else -> null
                            }
                            val editable = blocked == null
                            attrs += AxmlAttribute(
                                attrIndex = i,
                                name = name,
                                nameIndex = aName,
                                namespaceUri = nsUri,
                                namespaceIndex = aNs,
                                prefix = nsUri?.let { namespaceToPrefix[it] },
                                rawValue = raw,
                                rawIndex = aRaw,
                                valueType = dataType,
                                data = data,
                                stringIndex = stringIndex,
                                editable = editable,
                                blockedReason = blocked
                            )
                            if (editable) {
                                val valueIndex = stringIndex!!
                                slots += AxmlSlot(
                                    stringIndex = valueIndex,
                                    nodePath = path,
                                    nodeIndex = nodeIndex,
                                    kind = "attribute",
                                    attrIndex = i,
                                    attrName = name,
                                    attrNamespace = nsUri,
                                    textIndex = null,
                                    value = raw ?: pool.strings[valueIndex]
                                )
                            }
                        }
                        nodes += AxmlNode(
                            nodeIndex = nodeIndex,
                            path = path,
                            tag = tag,
                            nameIndex = nameIdx,
                            namespaceUri = pool.strings.getOrNull(nsIdx),
                            depth = pathStack.size - 1,
                            attributes = attrs,
                            texts = emptyList()
                        )
                        nodeIndex++
                    }
                    RES_XML_END_ELEMENT_TYPE -> {
                        requireHeader(headerSize, 16, "END_ELEMENT")
                        val nsIdx = s32(bytes, cursor + 16)
                        val nameIdx = s32(bytes, cursor + 20)
                        if (nsIdx >= 0) structural.add(nsIdx)
                        if (nameIdx >= 0) structural.add(nameIdx)
                        if (pathStack.isEmpty()) throw corrupt("END_ELEMENT 多余")
                        pathStack.removeLast()
                    }
                    RES_XML_CDATA_TYPE -> {
                        requireHeader(headerSize, 16, "CDATA")
                        val idx = s32(bytes, cursor + 16)
                        if (idx < 0 || idx >= pool.stringCount) {
                            throw corrupt("CDATA 字符串索引非法")
                        }
                        val parentPath = pathStack.lastOrNull()
                            ?: throw corrupt("CDATA 不在任何元素内")
                        // 文本挂在当前未闭合的父元素上（不能用 nodes.last()：子元素闭合后
                        // 列表末尾可能是已结束的兄弟节点）。
                        val parentIndex = nodes.indexOfLast { it.path == parentPath }
                        if (parentIndex < 0) {
                            throw corrupt("CDATA 父节点 $parentPath 不存在")
                        }
                        val parent = nodes[parentIndex]
                        val text = pool.strings[idx]
                        val editable = idx !in structural
                        // textIndex 为该节点内文本段序号（仅统计文本段，与子元素顺序无关）。
                        val textIndex = parent.texts.size
                        slots += AxmlSlot(
                            stringIndex = idx,
                            nodePath = parentPath,
                            nodeIndex = parent.nodeIndex,
                            kind = "text",
                            attrIndex = null,
                            attrName = null,
                            attrNamespace = null,
                            textIndex = textIndex,
                            value = text
                        )
                        val updatedTexts = parent.texts + AxmlText(
                            textIndex = textIndex,
                            value = text,
                            stringIndex = idx,
                            editable = editable
                        )
                        nodes[parentIndex] = parent.copy(texts = updatedTexts)
                    }
                    else -> {
                        // 未知 chunk：仅校验长度后跳过（本期不解析，也不修改其字节）。
                    }
                }
                cursor += chunkSize
            }
            if (cursor != bytes.size) {
                throw corrupt("chunk 遍历结束位置 $cursor != 文件长度 ${bytes.size}")
            }
            return AxmlDocument(
                entryName = entryName,
                pool = pool,
                resourceMapCount = resourceMapCount,
                nodes = nodes,
                slots = slots,
                structuralIndices = structural,
                fileBytes = bytes,
                poolEnd = pool.chunkStart + pool.chunkSize
            )
        }

        private fun requireHeader(headerSize: Int, expected: Int, name: String) {
            if (headerSize < expected) {
                throw corrupt("$name headerSize=$headerSize < $expected")
            }
        }

        private fun u16(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)

        private fun u32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xff) or
                ((b[o + 1].toInt() and 0xff) shl 8) or
                ((b[o + 2].toInt() and 0xff) shl 16) or
                ((b[o + 3].toInt() and 0xff) shl 24)

        private fun s32(b: ByteArray, o: Int): Int = u32(b, o)

        private fun corrupt(msg: String): SmaliPatchException =
            SmaliPatchException(AxmlErrorCode.AXML_CORRUPT, "AXML 损坏：$msg")
    }
}
