package com.aicode.feature.agent.domain.audit

import com.aicode.feature.agent.domain.model.AgentMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 G1：四层状态包组装器。历史字段缺失 / 空输入一律降级为空列表 / null，不抛异常。
 */
class AgentStatePackageBuilderTest {

    @Test
    fun emptyInputsProduceDefaultEmptyLayers() {
        val pkg = AgentStatePackageBuilder.build(
            history = emptyList(),
            userRequest = null,
            availableTools = emptyList()
        )

        assertNull(pkg.goalLayer.goalText)
        assertTrue(pkg.goalLayer.constraints.isEmpty())
        assertTrue(pkg.goalLayer.negations.isEmpty())
        assertTrue(pkg.progressLayer.completed.isEmpty())
        assertTrue(pkg.progressLayer.keyEvidence.isEmpty())
        assertTrue(pkg.factsLayer.observations.isEmpty())
        assertNull(pkg.factsLayer.latestExternalState)
        assertTrue(pkg.capabilityLayer.availableTools.isEmpty())
    }

    @Test
    fun goalLayerSplitsPlainConstraintsAndNegations() {
        val request = """
            修复登录页样式
            不要删除现有注释
        """.trimIndent()

        val pkg = AgentStatePackageBuilder.build(
            history = emptyList(),
            userRequest = request,
            availableTools = emptyList()
        )

        assertTrue(pkg.goalLayer.goalText!!.contains("修复登录页样式"))
        assertTrue(pkg.goalLayer.constraints.any { it.contains("修复登录页样式") })
        assertTrue(pkg.goalLayer.negations.any { it.contains("不要删除现有注释") })
    }

    @Test
    fun toolResultHistoryFeedsProgressAndFactsLayers() {
        val history = listOf(
            AgentMessage.UserMessage(content = "please read the file"),
            AgentMessage.ToolResultMessage(
                id = "tool-1",
                toolName = "readFile",
                result = "file: line one\nline two"
            ),
            AgentMessage.AssistantMessage(content = "I reviewed the contents")
        )

        val pkg = AgentStatePackageBuilder.build(
            history = history,
            userRequest = null,
            availableTools = listOf("readFile", "readFile", "writeFile")
        )

        assertTrue(pkg.progressLayer.completed.contains("readFile"))
        assertTrue(pkg.progressLayer.keyEvidence.any { it.contains("I reviewed the contents") })
        assertTrue(pkg.factsLayer.observations.any { it.contains("line one") })
        assertEquals("file: line one line two", pkg.factsLayer.observations.last())
        assertEquals(listOf("readFile", "writeFile"), pkg.capabilityLayer.availableTools)
    }

    @Test
    fun blankRequestAndUnknownHistoryDoNotThrow() {
        val pkg = AgentStatePackageBuilder.build(
            history = listOf(AgentMessage.UserMessage(content = "   ")),
            userRequest = "   ",
            availableTools = emptyList()
        )

        assertNull(pkg.goalLayer.goalText)
        assertTrue(pkg.goalLayer.constraints.isEmpty())
    }
}
