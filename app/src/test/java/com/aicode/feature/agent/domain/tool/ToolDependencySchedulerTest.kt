package com.aicode.feature.agent.domain.tool

import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 G5：工具依赖调度。独立调用进入并行组；资源引用无法判定的调用保守串行并记录备注；
 * 不同资源的写调用不被无差别串行。纯 JVM 单测，工具能力通过 mockk 提供。
 */
class ToolDependencySchedulerTest {

    private fun writeTool(): AgentTool {
        val tool = mockk<AgentTool>(relaxed = true)
        every { tool.name } returns "writeFile"
        every { tool.capabilities } returns setOf(ToolCapability.WRITE_WORKSPACE)
        every { tool.effectiveCapabilities(any()) } returns setOf(ToolCapability.WRITE_WORKSPACE)
        return tool
    }

    private fun readTool(): AgentTool {
        val tool = mockk<AgentTool>(relaxed = true)
        every { tool.name } returns "readFile"
        every { tool.capabilities } returns setOf(ToolCapability.READ_WORKSPACE)
        every { tool.effectiveCapabilities(any()) } returns setOf(ToolCapability.READ_WORKSPACE)
        return tool
    }

    private fun call(id: String, name: String, path: String? = null, command: String? = null): ToolCall {
        val args = mutableMapOf<String, JsonElement>()
        path?.let { args["path"] = JsonPrimitive(it) }
        command?.let { args["command"] = JsonPrimitive(it) }
        return ToolCall(id = id, name = name, arguments = JsonObject(args))
    }

    @Test
    fun callsWithoutResourceReferencesAreConservativelySerialWithNotes() {
        val scheduler = ToolDependencyScheduler { null }
        val plan = scheduler.schedule(
            listOf(
                call("c1", "explore"),
                call("c2", "search")
            )
        )

        assertEquals(2, plan.serialChains.size)
        assertTrue(plan.parallelGroups.all { it.isEmpty() })
        assertEquals(2, plan.notes.size)
        assertTrue(plan.notes.all { it.contains("保守串行") })
    }

    @Test
    fun writersOnDistinctResourcesRemainInParallelGroup() {
        val resolver: (String) -> AgentTool? = { writeTool() }
        val scheduler = ToolDependencyScheduler(resolver)

        val plan = scheduler.schedule(
            listOf(
                call("c1", "writeFile", path = "/tmp/a.txt"),
                call("c2", "writeFile", path = "/tmp/b.txt")
            )
        )

        assertEquals(0, plan.serialChains.size)
        assertEquals(setOf("c1", "c2"), plan.parallelGroups.flatMap { it }.map { it.id }.toSet())
    }

    @Test
    fun readersOnDistinctResourcesRemainInParallelGroup() {
        val resolver: (String) -> AgentTool? = { readTool() }
        val scheduler = ToolDependencyScheduler(resolver)

        val plan = scheduler.schedule(
            listOf(
                call("c1", "readFile", path = "/tmp/a.txt"),
                call("c2", "readFile", path = "/tmp/b.txt")
            )
        )

        assertEquals(0, plan.serialChains.size)
        assertEquals(setOf("c1", "c2"), plan.parallelGroups.flatMap { it }.map { it.id }.toSet())
    }

    @Test
    fun callsWithCommandTargetExtractResourceReference() {
        val scheduler = ToolDependencyScheduler { null }
        val plan = scheduler.schedule(
            listOf(call("c1", "Bash", command = "ls /tmp"))
        )

        // 命令目标被识别为资源引用；工具能力缺失时保守归入串行链。
        assertEquals(1, plan.serialChains.size)
        assertEquals("c1", plan.serialChains.single().single().id)
        assertTrue(plan.notes.isEmpty())
    }

    @Test
    fun writersOnSameResourceJoinOneSerialChain() {
        val resolver: (String) -> AgentTool? = { writeTool() }
        val scheduler = ToolDependencyScheduler(resolver)

        val plan = scheduler.schedule(
            listOf(
                call("c1", "writeFile", path = "/tmp/a.txt"),
                call("c2", "writeFile", path = "/tmp/a.txt")
            )
        )

        assertEquals(1, plan.serialChains.size)
        assertEquals(listOf("c1", "c2"), plan.serialChains.single().map { it.id })
        assertTrue(plan.parallelGroups.all { it.isEmpty() })
    }

    @Test
    fun readerSharingWriteResourceAppendsAfterWriteChain() {
        val resolver: (String) -> AgentTool? = { name -> if (name == "readFile") readTool() else writeTool() }
        val scheduler = ToolDependencyScheduler(resolver)

        val plan = scheduler.schedule(
            listOf(
                call("w1", "writeFile", path = "/tmp/a.txt"),
                call("r1", "readFile", path = "/tmp/a.txt")
            )
        )

        assertEquals(1, plan.serialChains.size)
        assertEquals(listOf("w1", "r1"), plan.serialChains.single().map { it.id })
    }

    @Test
    fun planPreservesCallIdentityForParallelGroup() {
        val resolver: (String) -> AgentTool? = { readTool() }
        val scheduler = ToolDependencyScheduler(resolver)
        val calls = listOf(
            call("c1", "readFile", path = "/tmp/a.txt"),
            call("c2", "readFile", path = "/tmp/b.txt"),
            call("c3", "readFile", path = "/tmp/c.txt")
        )

        val plan = scheduler.schedule(calls)

        assertEquals(calls.map { it.id }, plan.parallelGroups.flatMap { it }.map { it.id })
    }

    @Test
    fun independentReadsStayParallelWhileUnresolvedCallGoesSerialWithNote() {
        val resolver: (String) -> AgentTool? = { name -> if (name == "readFile") readTool() else null }
        val scheduler = ToolDependencyScheduler(resolver)

        val plan = scheduler.schedule(
            listOf(
                call("r1", "readFile", path = "/tmp/a.txt"),
                call("r2", "readFile", path = "/tmp/b.txt"),
                call("u1", "explore")
            )
        )

        // 两个独立读者留在同一并行组；资源引用无法判定的调用进入串行链并产生备注。
        assertEquals(1, plan.parallelGroups.size)
        assertEquals(setOf("r1", "r2"), plan.parallelGroups.flatMap { it }.map { it.id }.toSet())
        assertEquals(1, plan.serialChains.size)
        assertEquals("u1", plan.serialChains.single().single().id)
        assertTrue(plan.notes.isNotEmpty())
        assertTrue(plan.notes.all { it.contains("保守串行") })
    }
}
