package com.aicode.feature.agent.domain.tool

import com.aicode.feature.agent.domain.audit.SideEffectNatureClassifier

/**
 * 工具调用依赖与冲突排序结果（审计 G5）。
 *
 * [parallelGroups] 内的调用互不冲突，可并发执行；[serialChains] 内的调用必须按顺序串行，
 * 链与链之间也按列表顺序执行。调度结果只决定并发分组与顺序，不改变工具自身执行语义；
 * 既有 per-path `Mutex` 仍在执行层继续生效。
 */
data class ToolExecutionPlan(
    val parallelGroups: List<List<ToolCall>>,
    val serialChains: List<List<ToolCall>>,
    val notes: List<String>
)

private data class ScheduledEntry(
    val call: ToolCall,
    val refs: List<String>,
    val writes: List<String>,
    val reads: List<String>,
    /** 工具能力无法判定（tool 缺失或能力集为空）：保守串行，不放宽为并行。 */
    val conservative: Boolean
)

/**
 * 纯 Kotlin 工具依赖调度器（审计 G5），无 Android 依赖，便于单测。
 *
 * 规则：
 * - 读-读、互不相关的调用：并行；
 * - 同一资源上的写-写：归入同一串行链；
 * - 读-写触及同一资源：读者排在该写链之后；
 * - 资源引用无法判定：保守串行并记录备注；工具能力无法判定时同样保守串行；
 * - 不同资源、互不冲突的写调用仍留在并行组，不把所有写操作无差别串行。
 *
 * @param toolResolver 按工具名解析工具实例；返回 null 时按无能力信息保守处理。
 */
class ToolDependencyScheduler(
    private val toolResolver: (String) -> AgentTool?
) {
    fun schedule(calls: List<ToolCall>): ToolExecutionPlan {
        val entries = calls.map { call ->
            val tool = toolResolver(call.name)
            val refs = SideEffectNatureClassifier.resourceRefs(call)
            val writes = if (SideEffectNatureClassifier.touchesWrite(tool, call.arguments)) refs else emptyList()
            val reads = if (writes.isEmpty()) refs else emptyList()
            val conservative = tool == null || tool.effectiveCapabilities(call.arguments).isEmpty()
            ScheduledEntry(call, refs, writes, reads, conservative)
        }

        val notes = mutableListOf<String>()
        val chains = mutableListOf<MutableList<ScheduledEntry>>()
        val parallelEntries = mutableListOf<ScheduledEntry>()
        val chainByRef = mutableMapOf<String, Int>()
        // 单个写操作在确认没有其他写冲突前先留在并行组；后续同资源读者需要把它迁入写链。
        val parallelWriteByRef = mutableMapOf<String, ScheduledEntry>()

        // 写资源引用计数：判断该资源上是否存在写-写冲突（计数 > 1 才需要串行链）。
        val writeRefCount = entries.flatMap { it.writes }.groupingBy { it }.eachCount()

        for (entry in entries) {
            when {
                entry.refs.isEmpty() -> {
                    // 依赖无法判断：保守串行，避免跨资源误并行；备注供审计排查。
                    chains.add(mutableListOf(entry))
                    notes.add("调用 ${entry.call.name}（${entry.call.id}）资源引用无法判定，保守串行执行")
                }
                entry.conservative -> {
                    // 工具能力未知：保守串行，不放宽为并行；资源引用已提取，无需备注。
                    chains.add(mutableListOf(entry))
                }
                entry.writes.isNotEmpty() -> {
                    val conflicting = entry.writes.any { (writeRefCount[it] ?: 0) > 1 }
                    if (!conflicting) {
                        // 写资源与其他写调用不重叠：独立写调用仍可并行，不强制串行。
                        parallelEntries.add(entry)
                        entry.writes.forEach { parallelWriteByRef[it] = entry }
                    } else {
                        val sharedChain = entry.writes.firstNotNullOfOrNull { chainByRef[it] }
                        if (sharedChain != null) {
                            chains[sharedChain].add(entry)
                            entry.writes.forEach { chainByRef[it] = sharedChain }
                        } else {
                            val newIndex = chains.size
                            chains.add(mutableListOf(entry))
                            entry.writes.forEach { chainByRef[it] = newIndex }
                        }
                    }
                }
                else -> {
                    val sharedChain = entry.reads.firstNotNullOfOrNull { chainByRef[it] }
                    if (sharedChain != null) {
                        // 读者与写链共享资源：排在写链之后。
                        chains[sharedChain].add(entry)
                        entry.reads.forEach { chainByRef[it] = sharedChain }
                    } else {
                        val priorParallelWrite = entry.reads.firstNotNullOfOrNull {
                            parallelWriteByRef[it]
                        }
                        if (priorParallelWrite != null) {
                            // 写时只有一个写者，调度器先把它放在并行组；出现后续读者后，
                            // 将该写者提升为写链首元素，保证读不会先于写完成。
                            parallelEntries.remove(priorParallelWrite)
                            priorParallelWrite.writes.forEach(parallelWriteByRef::remove)
                            val newIndex = chains.size
                            chains.add(mutableListOf(priorParallelWrite, entry))
                            (priorParallelWrite.writes + entry.reads).distinct()
                                .forEach { chainByRef[it] = newIndex }
                        } else {
                            parallelEntries.add(entry)
                        }
                    }
                }
            }
        }

        val parallelGroups = listOf(parallelEntries.map { it.call })
        val serialChains = chains.map { chain -> chain.map { it.call } }
        return ToolExecutionPlan(
            parallelGroups = parallelGroups,
            serialChains = serialChains,
            notes = notes
        )
    }
}
