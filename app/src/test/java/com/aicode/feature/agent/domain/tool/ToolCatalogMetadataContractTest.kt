package com.aicode.feature.agent.domain.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCatalogMetadataContractTest {

    @Test
    fun registeredReverseAndPrivilegedToolsHaveCompleteCatalogMetadata() {
        val expected = listOf(
            "Root", "Shizuku", "UnpackApk", "UnpackDiagnose", "ReverseTriage", "RuntimeTrace",
            "R2", "DexSql", "Ddc", "Dae", "DexFinder", "DexForgeDump", "DexForgeControl",
            "LogHunterControl", "LogHunterLogs",
            "yucapture_status", "yucapture_control", "yucapture_records"
        )

        assertEquals(expected.size, ToolCatalogMetadata.registry.size)
        expected.forEach { toolName ->
            val metadata = ToolCatalogMetadata.metadataFor(toolName)

            assertTrue("$toolName group 不能为空", metadata.group.isNotBlank())
            assertTrue("$toolName summary 不能为空", metadata.summary.isNotBlank())
            assertTrue("$toolName 前置条件不能为空", metadata.prerequisites.isNotEmpty())
            assertTrue("$toolName 示例输入不能为空", metadata.exampleInput.isNotEmpty())
            assertTrue("$toolName 输出字段不能为空", metadata.outputFields.isNotEmpty())
            assertTrue("$toolName 关联工具不能为空", metadata.relatedTools.isNotEmpty())
            metadata.relatedTools.forEach { related ->
                assertTrue("$toolName 关联了不存在的工具 $related", ToolCatalogMetadata.registry.containsKey(related) )
            }
        }
    }

    @Test
    fun catalogMetadataGroupsAreStableForDirectoryListing() {
        val groups = ToolCatalogMetadata.registry.values.map { it.group }.distinct().sorted()
        assertTrue(groups.contains("privileged-shell"))
        assertTrue(groups.contains("reverse-unpacking"))
        assertTrue(groups.contains("reverse-analysis"))
        assertTrue(groups.contains("reverse-runtime"))
    }
}
