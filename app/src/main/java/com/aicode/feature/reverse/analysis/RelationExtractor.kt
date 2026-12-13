package com.aicode.feature.reverse.analysis

/**
 * 轻量结构化关系候选：从 DEX 可打印字符串中的类描述符和 `->` 成员线索，
 * 生成 owner -> target 的成员引用边。这里不解析 DEX 字节码，因此不能确认
 * `extends`、`implements` 或字段声明类型；真实继承/接口关系需要完整 DEX 类模型。
 */
data class RelationNode(
    val className: String
)

data class RelationEdge(
    val kind: String,
    val owner: String,
    val target: String,
    val member: String,
    val evidence: String
)

data class RelationGraph(
    val nodes: List<RelationNode>,
    val edges: List<RelationEdge>
)

object RelationExtractor {

    private val methodRefRegex = Regex(
        """L(?<owner>[A-Za-z0-9_$/]+);->(?<member>[A-Za-z0-9_$<>]+)\((?<args>[^)]*)\)(?<returnType>[A-Za-z0-9_$/;<>\[\];]*)"""
    )
    private val fieldRefRegex = Regex(
        """L(?<owner>[A-Za-z0-9_$/]+);->(?<member>[A-Za-z0-9_$<>]+):(?<type>[A-Za-z0-9_$/;<>\[\];]*)"""
    )
    private val classDescriptorRegex = Regex("""L[A-Za-z0-9_$/]+;""")

    fun extract(strings: List<String>): RelationGraph {
        val nodes = LinkedHashSet<String>()
        val edges = LinkedHashSet<RelationEdge>()

        strings.forEach { token ->
            methodRefRegex.findAll(token).forEach { match ->
                val owner = match.groups["owner"]?.value.orEmpty()
                val member = match.groups["member"]?.value.orEmpty()
                val args = match.groups["args"]?.value.orEmpty()
                val returnType = match.groups["returnType"]?.value.orEmpty()
                val target = descriptors(returnType).firstOrNull() ?: descriptors(args).firstOrNull().orEmpty()
                if (owner.isNotBlank() && member.isNotBlank()) {
                    nodes.add(owner)
                    if (target.isNotBlank()) nodes.add(target)
                    if (target.isNotBlank()) {
                        edges.add(RelationEdge("METHOD_REF", owner, target, member, token.take(160)))
                    }
                }
            }
            fieldRefRegex.findAll(token).forEach { match ->
                val owner = match.groups["owner"]?.value.orEmpty()
                val member = match.groups["member"]?.value.orEmpty()
                val target = descriptors(match.groups["type"]?.value.orEmpty()).firstOrNull().orEmpty()
                if (owner.isNotBlank() && member.isNotBlank() && target.isNotBlank()) {
                    nodes.add(owner)
                    nodes.add(target)
                    edges.add(RelationEdge("FIELD_REF", owner, target, member, token.take(160)))
                }
            }
            classDescriptorRegex.findAll(token).forEach { match ->
                val className = match.value.removePrefix("L").removeSuffix(";")
                if (className.isNotBlank()) nodes.add(className)
            }
        }

        return RelationGraph(
            nodes = nodes.map { RelationNode(it) }.take(120),
            edges = edges.take(80).toList()
        )
    }

    private fun descriptors(text: String): List<String> {
        return classDescriptorRegex.findAll(text)
            .map { it.value.removePrefix("L").removeSuffix(";") }
            .toList()
    }
}
