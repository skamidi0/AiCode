package com.aicode.feature.reverse.analysis

/**
 * 从 DEX 可打印字符串中提取轻量引用候选。这里只识别类描述符和 `->` 成员线索，
 * 不解析 DEX 字节码；结果不能替代 DexSQL/DexFinder 的真实方法、字段和交叉引用查询。
 */
data class ReferenceCandidate(
    val kind: String,
    val owner: String,
    val member: String,
    val evidence: String
)

object ReferenceExtractor {

    private val methodRefRegex = Regex(
        """L(?<owner>[A-Za-z0-9_$/]+);->(?<member>[A-Za-z0-9_$<>]+)\((?<args>[^)]*)\)(?<returnType>[A-Za-z0-9_$/;<>\[\]]*)"""
    )
    private val fieldRefRegex = Regex(
        """L(?<owner>[A-Za-z0-9_$/]+);->(?<member>[A-Za-z0-9_$<>]+):(?<type>[A-Za-z0-9_$/;<>\[\]]*)"""
    )
    private val classDescriptorRegex = Regex("""L[A-Za-z0-9_$/]+;""")

    fun extract(strings: List<String>): List<ReferenceCandidate> {
        val out = LinkedHashSet<ReferenceCandidate>()
        strings.forEach { token ->
            methodRefRegex.findAll(token).forEach { match ->
                val owner = match.groups["owner"]?.value.orEmpty()
                val member = match.groups["member"]?.value.orEmpty()
                if (owner.isNotBlank() && member.isNotBlank()) {
                    out.add(ReferenceCandidate("METHOD", owner, member, token.take(160)))
                }
            }
            fieldRefRegex.findAll(token).forEach { match ->
                val owner = match.groups["owner"]?.value.orEmpty()
                val member = match.groups["member"]?.value.orEmpty()
                if (owner.isNotBlank() && member.isNotBlank()) {
                    out.add(ReferenceCandidate("FIELD", owner, member, token.take(160)))
                }
            }
            classDescriptorRegex.findAll(token).forEach { match ->
                val owner = match.value.removePrefix("L").removeSuffix(";")
                if (owner.isNotBlank()) {
                    out.add(ReferenceCandidate("CLASS", owner, "", token.take(160)))
                }
            }
        }
        return out.take(80).toList()
    }
}
