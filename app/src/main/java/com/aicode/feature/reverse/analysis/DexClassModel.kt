package com.aicode.feature.reverse.analysis

import com.aicode.feature.reverse.triage.ResolvedApk
import java.util.zip.ZipFile

data class DexClassField(
    val name: String,
    val type: String
)

data class DexClassEntry(
    val className: String,
    val superclass: String?,
    val interfaces: List<String>,
    val fields: List<DexClassField>
)

data class DexClassModel(
    val entries: List<DexClassEntry>,
    val dexFileCount: Int,
    val parseErrors: List<String>
)

/**
 * 轻量 DEX 类模型：解析 superclass、接口列表和字段声明类型。
 *
 * 这是静态 DEX 表模型，不运行目标进程；方法原型、注解与 Kotlin metadata 名称恢复属于后续范围。
 */
object DexClassModelExtractor {

    private const val NO_INDEX = 0xffffffff.toInt()
    private const val MAX_ENTRIES = 300

    fun extract(apks: List<ResolvedApk>): DexClassModel {
        val entries = mutableListOf<DexClassEntry>()
        val errors = mutableListOf<String>()
        var dexCount = 0

        apks.forEach { apk ->
            runCatching {
                ZipFile(apk.file).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory && it.name.matches(Regex("classes.*\\.dex")) }
                        .forEach { entry ->
                            dexCount++
                            val bytes = zip.getInputStream(entry).use { it.readBytes() }
                            val model = parse(bytes)
                            entries += model.entries
                            errors += model.parseErrors.map { "${entry.name}: $it" }
                        }
                }
            }.onFailure { errors += "${apk.file.name}: ${it.message ?: it.javaClass.simpleName}" }
        }

        return DexClassModel(
            entries = entries.take(MAX_ENTRIES),
            dexFileCount = dexCount,
            parseErrors = errors.take(20)
        )
    }

    fun parse(bytes: ByteArray): DexClassModel {
        if (bytes.size < 112 || !bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(100, 101, 120, 10))) {
            return DexClassModel(emptyList(), 0, emptyList())
        }

        return runCatching {
            val header = Header(
                stringIdsSize = u32(bytes, 52),
                stringIdsOff = u32(bytes, 56),
                typeIdsSize = u32(bytes, 60),
                typeIdsOff = u32(bytes, 64),
                fieldIdsSize = u32(bytes, 76),
                fieldIdsOff = u32(bytes, 80),
                classDefsSize = u32(bytes, 92),
                classDefsOff = u32(bytes, 96)
            )
            val strings = readStrings(bytes, header)
            val types = readTypes(bytes, header, strings)
            val fields = readFieldIds(bytes, header, types, strings)
            val entries = mutableListOf<DexClassEntry>()

            for (i in 0 until header.classDefsSize) {
                if (entries.size >= MAX_ENTRIES) break
                val defOff = header.classDefsOff + i * 32
                val classIdx = u32(bytes, defOff)
                val superIdx = u32(bytes, defOff + 8)
                val interfacesOff = u32(bytes, defOff + 12)
                val classDataOff = u32(bytes, defOff + 20)

                val className = types.getOrNull(classIdx) ?: continue
                val superclass = types.takeIf { superIdx != NO_INDEX }?.getOrNull(superIdx)
                val interfaces = readInterfaceTypes(bytes, interfacesOff, types)
                val declaredFields = readClassDataFields(bytes, classDataOff, fields)
                entries += DexClassEntry(className, superclass, interfaces, declaredFields)
            }

            DexClassModel(entries, 1, emptyList())
        }.getOrElse { DexClassModel(emptyList(), 1, listOf(it.message ?: it.javaClass.simpleName)) }
    }

    private data class Header(
        val stringIdsSize: Int,
        val stringIdsOff: Int,
        val typeIdsSize: Int,
        val typeIdsOff: Int,
        val fieldIdsSize: Int,
        val fieldIdsOff: Int,
        val classDefsSize: Int,
        val classDefsOff: Int
    )

    private data class FieldId(val type: String, val name: String)

    private fun readStrings(bytes: ByteArray, header: Header): List<String> {
        val out = ArrayList<String>(header.stringIdsSize)
        for (i in 0 until header.stringIdsSize) {
            val off = u32(bytes, header.stringIdsOff + i * 4)
            val afterUleb = nextUlebOffset(bytes, off)
            val end = bytes.indexOf(0, afterUleb).takeIf { it > afterUleb } ?: bytes.size
            out += runCatching { bytes.copyOfRange(afterUleb, end).toString(Charsets.UTF_8) }.getOrDefault("")
        }
        return out
    }

    private fun readTypes(bytes: ByteArray, header: Header, strings: List<String>): List<String> {
        val out = ArrayList<String>(header.typeIdsSize)
        for (i in 0 until header.typeIdsSize) {
            val descriptorIdx = u32(bytes, header.typeIdsOff + i * 4)
            out += strings.getOrElse(descriptorIdx) { "" }
        }
        return out
    }

    private fun readFieldIds(
        bytes: ByteArray,
        header: Header,
        types: List<String>,
        strings: List<String>
    ): List<FieldId> {
        val out = ArrayList<FieldId>(header.fieldIdsSize)
        for (i in 0 until header.fieldIdsSize) {
            val off = header.fieldIdsOff + i * 8
            val typeIdx = u16(bytes, off + 2)
            val nameIdx = u16(bytes, off + 4)
            out += FieldId(types.getOrElse(typeIdx) { "" }, strings.getOrElse(nameIdx) { "" })
        }
        return out
    }

    private fun readInterfaceTypes(bytes: ByteArray, off: Int, types: List<String>): List<String> {
        if (off <= 0) return emptyList()
        val size = u32(bytes, off)
        return (0 until size).mapNotNull { i ->
            val idx = u32(bytes, off + 4 + i * 4)
            types.getOrNull(idx)
        }
    }

    private fun readClassDataFields(
        bytes: ByteArray,
        off: Int,
        fieldIds: List<FieldId>
    ): List<DexClassField> {
        if (off <= 0) return emptyList()
        var cursor = off
        val staticCount = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
        val instanceCount = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
        var fieldIndex = 0
        val fields = mutableListOf<DexClassField>()

        var remaining = staticCount + instanceCount
        while (remaining > 0) {
            remaining--
            if (fields.size >= 40) break
            val idxDiff = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
            readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor) // access flags
            fieldIndex += idxDiff
            fieldIds.getOrNull(fieldIndex)?.let { fields += DexClassField(it.name, it.type) }
        }
        return fields
    }

    private fun u32(bytes: ByteArray, off: Int): Int {
        if (off + 4 > bytes.size) return 0
        return (bytes[off].toInt() and 0xff) or
            ((bytes[off + 1].toInt() and 0xff) shl 8) or
            ((bytes[off + 2].toInt() and 0xff) shl 16) or
            ((bytes[off + 3].toInt() and 0xff) shl 24)
    }

    private fun u16(bytes: ByteArray, off: Int): Int {
        if (off + 2 > bytes.size) return 0
        return (bytes[off].toInt() and 0xff) or ((bytes[off + 1].toInt() and 0xff) shl 8)
    }

    private fun readUleb128(bytes: ByteArray, off: Int): Int {
        var value = 0
        var shift = 0
        var cursor = off
        while (cursor < bytes.size) {
            val b = bytes[cursor].toInt() and 0xff
            value = value or ((b and 0x7f) shl shift)
            cursor++
            if (b and 0x80 == 0) break
            shift += 7
        }
        return value
    }

    private fun nextUlebOffset(bytes: ByteArray, off: Int): Int {
        var cursor = off
        while (cursor < bytes.size) {
            val b = bytes[cursor].toInt() and 0xff
            cursor++
            if (b and 0x80 == 0) return cursor
        }
        return cursor
    }

    private fun ByteArray.indexOf(zero: Byte, start: Int): Int {
        for (i in start until size) if (this[i] == zero) return i
        return -1
    }
}
