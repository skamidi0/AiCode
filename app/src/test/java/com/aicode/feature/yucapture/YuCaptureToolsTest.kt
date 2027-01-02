package com.aicode.feature.yucapture

import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.yucapture.domain.YuCaptureBridge
import com.aicode.feature.yucapture.domain.YuCaptureConfig
import com.aicode.feature.yucapture.domain.YuCaptureConfigStore
import com.aicode.feature.yucapture.domain.YuCaptureErrorCode
import com.aicode.feature.yucapture.domain.YuCapturePackageProbe
import com.aicode.feature.yucapture.domain.YuCaptureQuery
import com.aicode.feature.yucapture.domain.YuCaptureRecordSummary
import com.aicode.feature.yucapture.domain.YuCaptureResult
import com.aicode.feature.yucapture.domain.YuCaptureStatus
import com.aicode.feature.yucapture.domain.YuCaptureTransport
import com.aicode.feature.yucapture.tool.YuCaptureControlTool
import com.aicode.feature.yucapture.tool.YuCaptureRecordsTool
import com.aicode.feature.yucapture.tool.YuCaptureStatusTool
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YuCaptureToolsTest {
    private class FakeProbe : YuCapturePackageProbe {
        override fun isInstalled() = true
        override fun openCompanion() = true
        override fun openInstallGuide() = true
    }

    private class FakeConfigStore : YuCaptureConfigStore {
        override fun current() = YuCaptureConfig()
        override fun save(config: YuCaptureConfig) {}
    }

    private class FakeTransport : YuCaptureTransport {
        override suspend fun initialize() {}
        override suspend fun callTool(name: String, arguments: JsonObject) = "{}"
    }

    private class FakeBridge : YuCaptureBridge(FakeProbe(), FakeTransport(), FakeConfigStore()) {
        var startCalled = false
        var stopCalled = false
        var recordsQuery: YuCaptureQuery? = null

        override suspend fun status(): YuCaptureResult<YuCaptureStatus> =
            YuCaptureResult.success(YuCaptureStatus(installed = true, serviceReachable = true, capturing = true), "ok")

        override suspend fun startCapture(): YuCaptureResult<String> {
            startCalled = true
            return YuCaptureResult.success("{\"ok\":true}", "started")
        }

        override suspend fun stopCapture(): YuCaptureResult<String> {
            stopCalled = true
            return YuCaptureResult.success("{\"ok\":true}", "stopped")
        }

        override suspend fun records(query: YuCaptureQuery): YuCaptureResult<List<YuCaptureRecordSummary>> {
            recordsQuery = query
            return YuCaptureResult.success(
                listOf(
                    YuCaptureRecordSummary(
                        id = 1, method = "GET", url = "https://example.com", host = "example.com",
                        status = 200, state = "完成", app = "Test", appId = "com.test"
                    )
                ),
                "ok"
            )
        }
    }

    @Test
    fun statusTool_hasSchemaMetadataAndReturnsSuccess() = runTest {
        val tool = YuCaptureStatusTool(FakeBridge())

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
        val bridge = FakeBridge()
        val tool = YuCaptureControlTool(bridge)

        assertEquals(ToolPermissionPolicy.ASK, tool.permissionPolicy)
        val invalid = tool.execute(mapOf("action" to JsonPrimitive("pause")))
        assertTrue(invalid is ToolResult.Error)
        assertEquals(YuCaptureErrorCode.INVALID_ARGUMENT, (invalid as ToolResult.Error).code)

        val request = tool.buildPermissionRequest("call-1", mapOf("action" to JsonPrimitive("start")), "start")
        assertTrue(request.title.contains("启动"))
        val success = tool.execute(mapOf("action" to JsonPrimitive("start")))
        assertTrue(success is ToolResult.Success)
        assertTrue(bridge.startCalled)
    }

    @Test
    fun recordsTool_capsLimitAndReturnsSummaryArray() = runTest {
        val bridge = FakeBridge()
        val tool = YuCaptureRecordsTool(bridge)

        val result = tool.execute(
            mapOf(
                "keyword" to JsonPrimitive("login"),
                "limit" to JsonPrimitive(999)
            )
        )

        assertTrue(result is ToolResult.Success)
        assertEquals(50, bridge.recordsQuery?.limit)
        val data = (result as ToolResult.Success).data.jsonObject
        assertEquals(JsonPrimitive(1), data["count"])
        assertTrue(data["records"].toString().contains("example.com"))
    }
}
