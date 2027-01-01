package com.aicode.feature.smali.domain.axml

import com.aicode.feature.smali.domain.SmaliPatchException

/**
 * 对已解析的 [AxmlDocument] 做“仅字符串池值”的二进制手术。
 *
 * 安全保证：
 * - 不改变字符串数量、顺序、索引、偏移表项数、resource map、styles 结构、XML chunk；
 * - 等长记录走原地覆盖（连 pool chunk 大小都不变）；
 * - 不等长记录重建字符串池：数据区重新计算偏移与 4 字节对齐填充，styles 原始字节
 *   整体搬迁，其后所有 XML chunk 原样跟随，顶层 RES_XML chunk size 同步更新；
 * - 字符串值替换后由调用方重新解析校验，任何越界/不一致都抛 [AXML_CORRUPT]，
 *   且不会写回半截文件。
 */
object AxmlBinaryEditor {

    /**
     * @return 修改后的完整 AXML 字节（长度可能变化）。
     * @throws SmaliPatchException [AxmlErrorCode.NOT_SUPPORTED] 当索引不是可编辑字符串；
     *         [AxmlErrorCode.AXML_CORRUPT] 当池结构在写入时不一致。
     */
    fun replaceString(doc: AxmlDocument, index: Int, newValue: String): ByteArray {
        if (index < 0 || index >= doc.stringCount) {
            throw SmaliPatchException(
                AxmlErrorCode.NO_MATCH,
                "字符串索引 $index 超出范围（共 ${doc.stringCount} 条）。",
                mapOf("stringIndex" to index.toString(), "stringCount" to doc.stringCount.toString())
            )
        }
        if (index in doc.structuralIndices) {
            throw SmaliPatchException(
                AxmlErrorCode.NOT_SUPPORTED,
                "索引 $index 是元素名/属性名/命名空间/资源映射等结构字符串，不允许修改。",
                mapOf("stringIndex" to index.toString(), "reason" to "structural_string")
            )
        }
        // 样式 span 记录的是字符区间；若改变 UTF-16 码元数量，区间可能失效。
        // 等长（码元数相同）重建不改变字符位置，可安全进行；长度变化在有样式时拒绝。
        if (doc.pool.styleCount > 0 &&
            doc.pool.strings[index].length != newValue.length
        ) {
            throw SmaliPatchException(
                AxmlErrorCode.NOT_SUPPORTED,
                "该字符串带样式 span，改变字符数量会使样式区间失效；本期仅允许等码元长度替换。",
                mapOf("stringIndex" to index.toString(), "reason" to "styled_string_length_change")
            )
        }
        val slot = doc.slots.firstOrNull { it.stringIndex == index }
        if (slot == null) {
            // 区分：结构串 / 非字符串类型，给出更明确的拒绝原因。
            val reason = when {
                index in doc.structuralIndices -> "structural_string"
                else -> "non_string_typed_value"
            }
            throw SmaliPatchException(
                AxmlErrorCode.NOT_SUPPORTED,
                "索引 $index 不是可编辑的属性/文本字符串值（$reason）。",
                mapOf(
                    "stringIndex" to index.toString(),
                    "reason" to reason,
                    "hint" to "元素名、属性名、命名空间、资源映射及整数/引用/布尔类型属性不允许修改；" +
                        "新增字符串索引、节点、属性或资源文件均不支持。"
                )
            )
        }

        val pool = doc.pool
        val inPlace = runCatching {
            AxmlStringPool.overwriteInPlace(pool, index, newValue)
        }.getOrElse {
            throw SmaliPatchException(AxmlErrorCode.AXML_CORRUPT, "等长原地写入失败：${it.message}")
        }

        return if (inPlace) {
            val out = doc.fileBytes.copyOf()
            System.arraycopy(
                pool.chunkBytes, 0, out, pool.chunkStart, pool.chunkSize
            )
            out
        } else {
            val newPoolBytes = try {
                AxmlStringPool.rebuild(pool, mapOf(index to newValue))
            } catch (e: SmaliPatchException) {
                throw e
            } catch (t: Throwable) {
                throw SmaliPatchException(
                    AxmlErrorCode.AXML_CORRUPT,
                    "重建字符串池失败：${t.message}"
                )
            }
            val head = doc.fileBytes.copyOfRange(0, 8)
            val tail = doc.fileBytes.copyOfRange(doc.poolEnd, doc.fileBytes.size)
            val newTotal = 8 + newPoolBytes.size + tail.size
            writeU32(head, 4, newTotal)
            val out = ByteArray(newTotal)
            System.arraycopy(head, 0, out, 0, head.size)
            System.arraycopy(newPoolBytes, 0, out, 8, newPoolBytes.size)
            System.arraycopy(tail, 0, out, 8 + newPoolBytes.size, tail.size)
            out
        }
    }

    private fun writeU32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
        b[o + 2] = ((v ushr 16) and 0xff).toByte()
        b[o + 3] = ((v ushr 24) and 0xff).toByte()
    }
}
