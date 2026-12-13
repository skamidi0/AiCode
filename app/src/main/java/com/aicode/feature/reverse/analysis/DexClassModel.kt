package com.aicode.feature.reverse.analysis

import com.aicode.feature.reverse.triage.ResolvedApk
import java.util.zip.ZipFile

data class DexClassField(
    val name: String,
    val type: String
)

data class DexClassMethod(
    val name: String,
    val returnType: String,
    val paramTypes: List<String>,
    val native: Boolean
)

data class DexClassEntry(
    val className: String,
    val superclass: String?,
    val interfaces: List<String>,
    val fields: List<DexClassField>,
    val methods: List<DexClassMethod>
)

data class KotlinNameMapping(
    val obfuscatedClassName: String,
    val recoveredClassName: String,
    val likelyKind: String,
    val source: String
)

data class DexClassModel(
    val entries: List<DexClassEntry>,
    val dexFileCount: Int,
    val parseErrors: List<String>,
    val nameMappings: List<KotlinNameMapping> = emptyList()
)

/**
 * 轻量 DEX 类模型：解析 superclass、接口列表、字段声明类型和方法原型。
 *
 * 这是静态 DEX 表模型，不运行目标进程；注解字节码、Kotlin metadata 编码值和真正原始符号名恢复不在首版承诺内。
 */
object DexClassModelExtractor {

    private const val NO_INDEX = 0xffffffff.toInt()
    private const val MAX_ENTRIES = 120
    private const val MAX_STRINGS = 20_000
    private const val MAX_TYPES = 12_000
    private const val MAX_FIELD_IDS = 12_000
    private const val MAX_PROTOS = 8_000
    private const val MAX_METHOD_IDS = 12_000
    private const val MAX_PARAMS = 16
    private const val MAX_CLASS_FIELDS = 32
    private const val MAX_CLASS_METHODS = 32
    private const val MAX_DEX_BYTES = 2L * 1024 * 1024
    private const val MAX_HEAP_USED_BYTES = 220L * 1024 * 1024
    private const val ACC_NATIVE = 0x00000100

    fun extract(apks: List<ResolvedApk>): DexClassModel {
        val entries = mutableListOf<DexClassEntry>()
        val errors = mutableListOf<String>()
        var dexCount = 0

        val usedHeap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        if (usedHeap > MAX_HEAP_USED_BYTES) {
            return DexClassModel(
                entries = emptyList(),
                dexFileCount = dexCount,
                parseErrors = listOf("堆内存占用过高，已跳过 DEX 类模型，避免 OOM")
            )
        }

        apks.forEach { apk ->
            if (entries.size >= MAX_ENTRIES) return@forEach
            runCatching {
                ZipFile(apk.file).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory && it.name.matches(Regex("classes.*\\.dex")) }
                        .forEach { entry ->
                            if (entries.size >= MAX_ENTRIES) return@forEach
                            dexCount++
                            if (entry.size > MAX_DEX_BYTES) return@forEach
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
            parseErrors = errors.take(20),
            nameMappings = entries.flatMap { buildMappings(it.className) }.take(120)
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
                protoIdsSize = u32(bytes, 68),
                protoIdsOff = u32(bytes, 72),
                fieldIdsSize = u32(bytes, 76),
                fieldIdsOff = u32(bytes, 80),
                methodIdsSize = u32(bytes, 84),
                methodIdsOff = u32(bytes, 88),
                classDefsSize = u32(bytes, 92),
                classDefsOff = u32(bytes, 96)
            )
            val strings = readStrings(bytes, header)
            val types = readTypes(bytes, header, strings)
            val fields = readFieldIds(bytes, header, types, strings)
            val protos = readProtos(bytes, header, types)
            val methods = readMethodIds(bytes, header, types, strings, protos)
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
                val (declaredFields, declaredMethods) = readClassData(bytes, classDataOff, fields, methods)
                entries += DexClassEntry(className, superclass, interfaces, declaredFields, declaredMethods)
            }

            DexClassModel(entries, 1, emptyList(), entries.flatMap { buildMappings(it.className) })
        }.getOrElse { DexClassModel(emptyList(), 1, listOf(it.message ?: it.javaClass.simpleName)) }
    }

    private data class Header(
        val stringIdsSize: Int,
        val stringIdsOff: Int,
        val typeIdsSize: Int,
        val typeIdsOff: Int,
        val protoIdsSize: Int,
        val protoIdsOff: Int,
        val fieldIdsSize: Int,
        val fieldIdsOff: Int,
        val methodIdsSize: Int,
        val methodIdsOff: Int,
        val classDefsSize: Int,
        val classDefsOff: Int
    )

    private data class FieldId(val type: String, val name: String)
    private data class ProtoId(val returnType: String, val paramTypes: List<String>)
    private data class MethodId(val name: String, val proto: ProtoId)

    private fun readStrings(bytes: ByteArray, header: Header): List<String> {
        val limit = minOf(header.stringIdsSize, MAX_STRINGS)
        val out = ArrayList<String>(limit)
        for (i in 0 until limit) {
            val off = u32(bytes, header.stringIdsOff + i * 4)
            val afterUleb = nextUlebOffset(bytes, off)
            val end = bytes.indexOf(0, afterUleb).takeIf { it > afterUleb } ?: bytes.size
            out += runCatching { bytes.copyOfRange(afterUleb, end).toString(Charsets.UTF_8) }.getOrDefault("")
        }
        return out
    }

    private fun readTypes(bytes: ByteArray, header: Header, strings: List<String>): List<String> {
        val limit = minOf(header.typeIdsSize, MAX_TYPES)
        val out = ArrayList<String>(limit)
        for (i in 0 until limit) {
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
        val limit = minOf(header.fieldIdsSize, MAX_FIELD_IDS)
        val out = ArrayList<FieldId>(limit)
        for (i in 0 until limit) {
            val off = header.fieldIdsOff + i * 8
            val typeIdx = u16(bytes, off + 2)
            val nameIdx = u16(bytes, off + 4)
            out += FieldId(types.getOrElse(typeIdx) { "" }, strings.getOrElse(nameIdx) { "" })
        }
        return out
    }

    private fun readProtos(bytes: ByteArray, header: Header, types: List<String>): List<ProtoId> {
        val limit = minOf(header.protoIdsSize, MAX_PROTOS)
        val out = ArrayList<ProtoId>(limit)
        for (i in 0 until limit) {
            val off = header.protoIdsOff + i * 12
            val returnTypeIdx = u32(bytes, off + 4)
            val paramsOff = u32(bytes, off + 8)
            val params = readParameterTypes(bytes, paramsOff, types)
            out += ProtoId(types.getOrElse(returnTypeIdx) { "" }, params)
        }
        return out
    }

    private fun readMethodIds(
        bytes: ByteArray,
        header: Header,
        types: List<String>,
        strings: List<String>,
        protos: List<ProtoId>
    ): List<MethodId> {
        val limit = minOf(header.methodIdsSize, MAX_METHOD_IDS)
        val out = ArrayList<MethodId>(limit)
        for (i in 0 until limit) {
            val off = header.methodIdsOff + i * 8
            val protoIdx = u16(bytes, off + 2)
            val nameIdx = u16(bytes, off + 4)
            val proto = protos.getOrElse(protoIdx) { ProtoId("", emptyList()) }
            out += MethodId(strings.getOrElse(nameIdx) { "" }, proto)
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

    private fun readParameterTypes(bytes: ByteArray, off: Int, types: List<String>): List<String> {
        if (off <= 0) return emptyList()
        val size = minOf(u32(bytes, off), MAX_PARAMS)
        return (0 until size).mapNotNull { i ->
            val idx = u32(bytes, off + 4 + i * 4)
            types.getOrNull(idx)
        }
    }

    private fun readClassData(
        bytes: ByteArray,
        off: Int,
        fieldIds: List<FieldId>,
        methodIds: List<MethodId>
    ): Pair<List<DexClassField>, List<DexClassMethod>> {
        if (off <= 0) return emptyList<DexClassField>() to emptyList()
        var cursor = off
        val staticFields = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
        val instanceFields = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
        val directMethods = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
        val virtualMethods = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)

        var fieldIndex = 0
        val fields = mutableListOf<DexClassField>()
        repeat(staticFields + instanceFields) {
            if (fields.size >= MAX_CLASS_FIELDS) return@repeat
            val idxDiff = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
            readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
            fieldIndex += idxDiff
            fieldIds.getOrNull(fieldIndex)?.let { fields += DexClassField(it.name, it.type) }
        }

        var methodIndex = 0
        val methods = mutableListOf<DexClassMethod>()
        repeat(directMethods + virtualMethods) {
            if (methods.size >= MAX_CLASS_METHODS) return@repeat
            val idxDiff = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
            val access = readUleb128(bytes, cursor); cursor = nextUlebOffset(bytes, cursor)
            methodIndex += idxDiff
            methodIds.getOrNull(methodIndex)?.let { method ->
                methods += DexClassMethod(
                    name = method.name,
                    returnType = method.proto.returnType,
                    paramTypes = method.proto.paramTypes,
                    native = access and ACC_NATIVE != 0
                )
            }
        }
        return fields to methods
    }

    fun mappingFor(className: String): KotlinNameMapping? = buildMappings(className).firstOrNull()

    private fun buildMappings(className: String): List<KotlinNameMapping> {
        val descriptor = className.removePrefix("L").removeSuffix(";")
        val simpleName = descriptor.substringAfterLast('/').replace('$', '.')
        val kind = when {
            simpleName.endsWith("Repository") -> "Repository"
            simpleName.endsWith("ViewModel") -> "ViewModel"
            simpleName.endsWith("UseCase") -> "UseCase"
            simpleName.endsWith("ServiceImpl") -> "Service"
            simpleName.endsWith("Impl") -> "Impl"
            else -> return emptyList()
        }
        return listOf(
            KotlinNameMapping(
                obfuscatedClassName = className,
                recoveredClassName = simpleName,
                likelyKind = kind,
                source = "class-name-suffix-heuristic"
            )
        )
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
