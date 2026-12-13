package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.reverse.ReverseDownloadSettingsRepository
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import com.aicode.feature.unpack.UnpackToolUpdater
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexForgeToolContractTest {

    private val controlTool = DexForgeControlTool(
        context = mockk(relaxed = true),
        ebpfUpdater = mockk(relaxed = true),
        downloadSettings = mockk(relaxed = true),
        runtimeTraceSettings = mockk(relaxed = true),
        mirrorTester = mockk(relaxed = true)
    )
    private val dumpTool = DexForgeTool(context = mockk<Context>(relaxed = true))
    private val registry = ToolRegistry().apply {
        register(controlTool.name, controlTool)
        register(dumpTool.name, dumpTool)
    }

    @Test
    fun registryExposesBothDexforgeTools() {
        assertTrue(registry.hasTool("DexForgeControl"))
        assertTrue(registry.hasTool("DexForgeDump"))
        assertNotNull(registry.getTool("DexForgeControl"))
        assertNotNull(registry.getTool("DexForgeDump"))
    }

    @Test
    fun controlMetadataIsStructuredAndLinkedToDump() {
        assertEquals("reverse-unpacking", controlTool.metadata.group)
        assertTrue(controlTool.metadata.summary.isNotBlank())
        assertTrue(controlTool.metadata.prerequisites.isNotEmpty())
        assertTrue(controlTool.metadata.outputFields.isNotEmpty())
        assertTrue(controlTool.metadata.relatedTools.contains("DexForgeDump"))
    }

    @Test
    fun dumpMetadataIsStructuredAndLinkedToControl() {
        assertEquals("reverse-unpacking", dumpTool.metadata.group)
        assertTrue(dumpTool.metadata.summary.isNotBlank())
        assertTrue(dumpTool.metadata.prerequisites.isNotEmpty())
        assertTrue(dumpTool.metadata.outputFields.isNotEmpty())
        assertTrue(dumpTool.metadata.relatedTools.contains("DexForgeControl"))
    }

    @Test
    fun controlActionSchemaMatchesRegisteredActionSet() {
        val expected = listOf(
            "help", "status", "inspect", "pids", "listApps", "launch", "settingsGet", "settingsSet",
            "ebpfStatus", "ebpfCheck", "ebpfUpdate", "ebpfTest", "fridaStatus", "fridaSetup",
            "terminalRuntimes", "terminalLaunch", "engines", "catalog", "applyPacker", "scripts",
            "scriptContent", "exportScript", "upstream", "traceStatus", "traceSet", "mirrors",
            "mirrorMode", "mirrorSelect", "mirrorFilter", "mirrorToggle", "mirrorFallback",
            "mirrorAdd", "mirrorDelete", "mirrorTest", "mirrorTestAll", "denylist"
        )
        val actionParam = controlTool.parameters.getValue("action")
        assertTrue(actionParam.required)
        assertEquals(expected, actionParam.enum)
    }

    @Test
    fun requiredAndPaginationParametersAreDeclared() {
        assertTrue(controlTool.parameters.getValue("action").required)
        assertNotNull(controlTool.parameters["offset"])
        assertNotNull(controlTool.parameters["limit"])

        assertTrue(dumpTool.parameters.getValue("package").required)
        assertNotNull(dumpTool.parameters["offset"])
        assertNotNull(dumpTool.parameters["limit"])
    }
}
