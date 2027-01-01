package com.aicode.feature.smali

import com.aicode.feature.smali.domain.AxmlPatchRequest
import com.aicode.feature.smali.domain.SmaliPatchException
import com.aicode.feature.smali.domain.axml.AxmlBinaryEditor
import com.aicode.feature.smali.domain.axml.AxmlDocument
import com.aicode.feature.smali.domain.axml.AxmlErrorCode
import com.aicode.feature.smali.domain.axml.AxmlStringPool
import com.aicode.feature.smali.domain.axml.AxmlTargetResolver
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实二进制 AXML 夹具上的解析/定位/编辑/拒绝路径测试（纯 JVM）。
 */
class AxmlDocumentEditTest {

    private val bytes: ByteArray by lazy {
        javaClass.getResourceAsStream("/smali/AndroidManifest.xml")!!.use { it.readBytes() }
    }

    private fun doc(): AxmlDocument = AxmlDocument.parse("AndroidManifest.xml", bytes)

    private fun patchReq(
        oldValue: String? = null,
        newValue: String? = "全新值-2027",
        nodePath: String? = null,
        attrName: String? = null,
        attrIndex: Int? = null,
        textIndex: Int? = null,
        stringIndex: Int? = null
    ) = AxmlPatchRequest(
        action = "patch",
        apkPath = "base.apk",
        entry = "AndroidManifest.xml",
        nodePath = nodePath,
        attrName = attrName,
        attrIndex = attrIndex,
        textIndex = textIndex,
        stringIndex = stringIndex,
        oldValue = oldValue,
        newValue = newValue
    )

    @Test fun parse_realManifest_exposesNodesAttributesAndStrings() {
        val d = doc()
        assertTrue("节点数应 > 10", d.nodes.size > 10)
        assertTrue("字符串数应为 156", d.stringCount == 156)
        val manifest = d.nodes.first { it.tag == "manifest" }
        assertEquals("manifest[1]", manifest.path)
        val pkg = manifest.attributes.first { it.name == "package" }
        assertEquals(3, pkg.valueType)
        assertTrue(pkg.editable)
        assertEquals("com.skimd.debug", pkg.rawValue)
        assertNotNull(pkg.stringIndex)
        // 引用类型的 label/theme 必须标记为不可编辑。
        val application = d.nodes.first { it.tag == "application" }
        val label = application.attributes.first { it.name == "label" }
        assertFalse(label.editable)
        assertEquals("non_string_typed_value", label.blockedReason)
        assertEquals(1, label.valueType)
    }

    @Test fun uniqueOldValue_variableLength_reencodeAndReparse() {
        val d = doc()
        val target = d.slots
            .filter { it.value.isNotEmpty() }
            .groupBy { it.value }
            .entries.first { it.value.size == 1 }
            .value.first()

        val newVal = target.value + "-变长后缀-测试"
        val resolved = AxmlTargetResolver.resolve(d, patchReq(oldValue = target.value, newValue = newVal))
        val patched = AxmlBinaryEditor.replaceString(d, resolved.stringIndex, newVal)

        val reparsed = AxmlDocument.parse("AndroidManifest.xml", patched)
        assertEquals(newVal, reparsed.pool.strings[resolved.stringIndex])
        // 字符串数量/顺序不变。
        assertEquals(d.stringCount, reparsed.stringCount)
        d.pool.strings.indices.forEach { i ->
            if (i != resolved.stringIndex) {
                assertEquals("索引 $i 不应变化", d.pool.strings[i], reparsed.pool.strings[i])
            }
        }
        assertEquals(d.nodes.size, reparsed.nodes.size)
        assertEquals(d.resourceMapCount, reparsed.resourceMapCount)
    }

    @Test fun equalLengthReplacement_inPlace_onlyTargetRecordBytesChange() {
        val d = doc()
        // package 是 ASCII 可编辑串，构造等 UTF-16 码元长度的新值。
        val pkgSlot = d.slots.first { it.value == "com.skimd.debug" }
        val oldVal = pkgSlot.value
        val newVal = oldVal.map { 'x' }.joinToString("")
        assertEquals(oldVal.length, newVal.length)

        val oldRecordLen = AxmlStringPool.encodeRecord(oldVal, d.pool.utf8).size
        val recordStart = 8 + d.pool.stringsStart + d.pool.offsets[pkgSlot.stringIndex]

        val patched = AxmlBinaryEditor.replaceString(d, pkgSlot.stringIndex, newVal)
        assertEquals("等长替换不应改变文件总长度", bytes.size, patched.size)

        // 目标记录之外的所有字节必须与原文件一致（就地覆盖）。
        for (i in bytes.indices) {
            val inRecord = i >= recordStart && i < recordStart + oldRecordLen
            if (!inRecord) {
                assertEquals("记录外字节 $i 被改动", bytes[i], patched[i])
            }
        }
        val reparsed = AxmlDocument.parse("AndroidManifest.xml", patched)
        assertEquals(newVal, reparsed.pool.strings[pkgSlot.stringIndex])
    }

    @Test fun locator_nodePathAndAttrIndex_editsWithoutOldValue() {
        val d = doc()
        val slot = d.slots.first { it.nodePath.contains("application") }
        val req = patchReq(
            newValue = "定位修改-值",
            nodePath = slot.nodePath,
            attrIndex = slot.attrIndex
        )
        val resolved = AxmlTargetResolver.resolve(d, req)
        assertEquals(slot.stringIndex, resolved.stringIndex)
        val patched = AxmlBinaryEditor.replaceString(d, resolved.stringIndex, "定位修改-值")
        val reparsed = AxmlDocument.parse("AndroidManifest.xml", patched)
        assertEquals("定位修改-值", reparsed.pool.strings[resolved.stringIndex])
    }

    @Test fun ambiguity_repeatedValue_returnsAmbiguousWithCandidates() {
        val d = doc()
        val repeated = d.slots
            .filter { it.value.isNotEmpty() }
            .groupBy { it.value }
            .entries.firstOrNull { it.value.size > 1 }
            ?: error("真实夹具应存在被多个属性引用的重复字符串值")

        val ex = assertThrows(AxmlErrorCode.AMBIGUOUS_MATCH) {
            AxmlTargetResolver.resolve(d, patchReq(oldValue = repeated.key, newValue = "x"))
        }
        assertTrue(ex.details["candidates"]?.contains("nodePath") == true)
        assertTrue("应报告匹配数", ex.message?.contains("多处") == true)
    }

    @Test fun noMatch_returnsNoMatch() {
        val d = doc()
        val ex = assertThrows(AxmlErrorCode.NO_MATCH) {
            AxmlTargetResolver.resolve(
                d,
                patchReq(oldValue = "this-value-does-not-exist-xyz-12345", newValue = "x")
            )
        }
        assertEquals(AxmlErrorCode.NO_MATCH, ex.code)
    }

    @Test fun structuralString_elementName_rejected() {
        val d = doc()
        val nameIndex = d.nodes.first().nameIndex
        val ex = assertThrows(AxmlErrorCode.NOT_SUPPORTED) {
            AxmlTargetResolver.resolve(d, patchReq(stringIndex = nameIndex, newValue = "hacked"))
        }
        assertEquals("structural_string", ex.details["reason"])
    }

    @Test fun nonStringTypedAttribute_reference_rejected() {
        val d = doc()
        val application = d.nodes.first { it.tag == "application" }
        val ex = assertThrows(AxmlErrorCode.NOT_SUPPORTED) {
            AxmlTargetResolver.resolve(
                d,
                patchReq(nodePath = application.path, attrName = "label", newValue = "x")
            )
        }
        assertEquals("non_string_typed_value", ex.details["reason"])
        assertEquals(1, ex.details["valueType"]?.toInt())
    }

    @Test fun nodeNotFound_andAttributeNotFound() {
        val d = doc()
        assertThrows(AxmlErrorCode.NODE_NOT_FOUND) {
            AxmlTargetResolver.resolve(
                d,
                patchReq(nodePath = "manifest/doesNotExist[1]", attrName = "label", newValue = "x")
            )
        }
        val application = d.nodes.first { it.tag == "application" }
        assertThrows(AxmlErrorCode.ATTRIBUTE_NOT_FOUND) {
            AxmlTargetResolver.resolve(
                d,
                patchReq(nodePath = application.path, attrName = "noSuchAttribute", newValue = "x")
            )
        }
    }

    @Test fun emptyNewValue_isAllowedForLocatorEdit() {
        val d = doc()
        val slot = d.slots.first { it.nodePath.contains("application") }
        val resolved = AxmlTargetResolver.resolve(
            d,
            patchReq(nodePath = slot.nodePath, attrIndex = slot.attrIndex, newValue = "")
        )
        val patched = AxmlBinaryEditor.replaceString(d, resolved.stringIndex, "")
        val reparsed = AxmlDocument.parse("AndroidManifest.xml", patched)
        assertEquals("", reparsed.pool.strings[resolved.stringIndex])
    }

    @Test fun nonBinaryTextXml_rejected() {
        val text = "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" />"
        val ex = assertThrows(AxmlErrorCode.AXML_NOT_BINARY) {
            AxmlDocument.parse("AndroidManifest.xml", text.toByteArray())
        }
        assertEquals(AxmlErrorCode.AXML_NOT_BINARY, ex.code)
    }

    @Test fun truncatedBinary_rejectedAsCorrupt() {
        val truncated = bytes.copyOf(bytes.size / 2)
        val ex = assertThrows(AxmlErrorCode.AXML_CORRUPT) {
            AxmlDocument.parse("AndroidManifest.xml", truncated)
        }
        assertEquals(AxmlErrorCode.AXML_CORRUPT, ex.code)
    }

    @Test fun replacementOutOfRange_returnsNoMatch() {
        val d = doc()
        val ex = assertThrows(AxmlErrorCode.NO_MATCH) {
            AxmlBinaryEditor.replaceString(d, 99999, "x")
        }
        assertEquals(AxmlErrorCode.NO_MATCH, ex.code)
    }

    private fun assertThrows(expectedCode: String, block: () -> Unit): SmaliPatchException {
        try {
            block()
        } catch (e: SmaliPatchException) {
            assertEquals(expectedCode, e.code)
            return e
        }
        throw AssertionError("期望抛出 $expectedCode，但未抛出")
    }
}
