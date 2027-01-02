package com.aicode.feature.yucapture

import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.yucapture.domain.YuCaptureBridge
import com.aicode.feature.yucapture.domain.YuCaptureErrorCode
import com.aicode.feature.yucapture.domain.YuCaptureQuery
import com.aicode.feature.yucapture.domain.YuCaptureRecordSummary
import com.aicode.feature.yucapture.domain.YuCaptureResult
import com.aicode.feature.yucapture.domain.YuCaptureStatus
import com.aicode.feature.yucapture.tool.YuCaptureControlTool
import com.aicode.feature.yucapture.tool.YuCaptureRecordsTool
import com.aicode.feature.yucapture.tool.YuCaptureStatusTool
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YuCaptureToolsTest {
    private fun sampleRecord() = YuCaptureRecordSummary(
        id = 1,
        method = "GET",
        url = "https://example.com/login",
        host = "example.com",
        status = 200,
        state = "完成",
        app = "Test",
        appId = "com.test",
        type = "https",
        contentType = "application/json",
        protocol = "HTTP/1.1",
        durationMs = 12,
        reqBodyBytes = 0,
        respBodyBytes = 128,
        reqBodyTruncated = false,
        respBodyTruncated = false,
        note = ""
    )

    @Test
    fun statusTool_hasSchemaMetadataAndReturnsSuccess() = runTest {
        val bridge = mockk<YuCaptureBridge>()
        coEvery { bridge.status() } returns YuCaptureResult.success(
            YuCaptureStatus(installed = true, serviceReachable = true, capturing = true),
            "ok"
        )
        val tool = YuCaptureStatusTool(bridge)

        assertEquals("yucapture_status", tool.name)
        assertTrue(tool.description.isNotBlank())
        assertEquals(ToolPermissionPolicy.AUTO_APPROVE, tool.permissionPolicy)
        assertTrue(tool.metadata.prerequisites.isNotEmpty())
        val result = tool.execute(emptyMap())

        assertTrue(result is ToolResult.Success)
        val data = (result as ToolResult.Success).data
        assertEquals(JsonPrimitive(true), data.jsonObject["installed"])
    }

    @Test
    fun controlTool_requiresAskAndValidatesAction() = runTest {
        val bridge = mockk<YuCaptureBridge>()
        coEvery { bridge.startCapture() } returns YuCaptureResult.success("{\"ok\":true}", "started")
        val tool = YuCaptureControlTool(bridge)

        assertEquals(ToolPermissionPolicy.ASK, tool.permissionPolicy)
        val invalid = tool.execute(mapOf("action" to JsonPrimitive("pause")))
        assertTrue(invalid is ToolResult.Error)
        assertEquals(YuCaptureErrorCode.INVALID_ARGUMENT, (invalid as ToolResult.Error).code)

        val request = tool.buildPermissionRequest("call-1", mapOf("action" to JsonPrimitive("start")), "start")
        assertTrue(request.title.contains("启动"))
        val success = tool.execute(mapOf("action" to JsonPrimitive("start")))
        assertTrue(success is ToolResult.Success)
        coVerify(exactly = 1) { bridge.startCapture() }
    }

    @Test
    fun recordsTool_capsLimitAndReturnsSummaryArray() = runTest {
        val bridge = mockk<YuCaptureBridge>()
        val queries = mutableListOf<YuCaptureQuery>()
        coEvery { bridge.records(capture(queries)) } returns YuCaptureResult.success(
            listOf(sampleRecord()),
            "ok"
        )
        val tool = YuCaptureRecordsTool(bridge)

        val result = tool.execute(
            mapOf(
                "keyword" to JsonPrimitive("login"),
                "limit" to JsonPrimitive(999)
            )
        )

        assertTrue(result is ToolResult.Success)
        assertEquals(50, queries.single().limit)
        val data = (result as ToolResult.Success).data.jsonObject
        assertEquals(JsonPrimitive(1), data["count"])
        assertTrue(data["records"].toString().contains("example.com"))
    }
}
