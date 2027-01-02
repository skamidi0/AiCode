package com.aicode.feature.yucapture

import com.aicode.feature.yucapture.domain.YuCaptureBridge
import com.aicode.feature.yucapture.domain.YuCaptureConfig
import com.aicode.feature.yucapture.domain.YuCaptureConfigStore
import com.aicode.feature.yucapture.domain.YuCaptureErrorCode
import com.aicode.feature.yucapture.domain.YuCapturePackageProbe
import com.aicode.feature.yucapture.domain.YuCaptureQuery
import com.aicode.feature.yucapture.domain.YuCaptureTransport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YuCaptureBridgeTest {
    private class FakeProbe(var installed: Boolean) : YuCapturePackageProbe {
        var openCount = 0
        override fun isInstalled() = installed
        override fun openCompanion(): Boolean { openCount++; return true }
        override fun openInstallGuide(): Boolean = true
    }

    private class FakeConfigStore : YuCaptureConfigStore {
        var config = YuCaptureConfig()
        override fun current() = config
        override fun save(config: YuCaptureConfig) { this.config = config }
    }

    private class FakeTransport : YuCaptureTransport {
        val calls = mutableListOf<String>()
        var response = "{}"
        var failure: Throwable? = null
        override suspend fun initialize() {}
        override suspend fun callTool(name: String, arguments: JsonObject): String {
            calls += name
            failure?.let { throw it }
            return response
        }
    }

    @Test
    fun notInstalled_statusReturnsStableErrorWithoutThrowing() = runTest {
        val bridge = YuCaptureBridge(FakeProbe(false), FakeTransport(), FakeConfigStore())

        val result = bridge.status()

        assertFalse(result.ok)
        assertEquals(YuCaptureErrorCode.NOT_INSTALLED, result.code)
    }

    @Test
    fun installedButMcpUnreachable_mapsToNotRunning() = runTest {
        val transport = FakeTransport().apply {
            failure = com.aicode.feature.yucapture.domain.YuCaptureException(
                YuCaptureErrorCode.MCP_UNAVAILABLE,
                "connect refused"
            )
        }
        val bridge = YuCaptureBridge(FakeProbe(true), transport, FakeConfigStore())

        val result = bridge.status()

        assertEquals(YuCaptureErrorCode.NOT_RUNNING, result.code)
    }

    @Test
    fun startCapture_callsUpstreamToolAndReturnsSuccess() = runTest {
        val transport = FakeTransport().apply { response = "{\"ok\":true,\"starting\":true}" }
        val bridge = YuCaptureBridge(FakeProbe(true), transport, FakeConfigStore())

        val result = bridge.startCapture()

        assertTrue(result.ok)
        assertEquals(listOf("start_capture"), transport.calls)
    }

    @Test
    fun records_arePagedSummaryAndSensitiveQueryMasked() = runTest {
        val transport = FakeTransport().apply {
            response = """
                {"records":[{"id":7,"method":"post","url":"https://api.example.com/login?token=secret123","host":"api.example.com","status":200,"state":"完成","durationMs":42,"reqBodyBytes":10,"respBodyBytes":20}]}
            """.trimIndent()
        }
        val bridge = YuCaptureBridge(FakeProbe(true), transport, FakeConfigStore())

        val result = bridge.records(YuCaptureQuery(keyword = "login", limit = 10))

        assertTrue(result.ok)
        val record = requireNotNull(result.data).single()
        assertEquals(7L, record.id)
        assertEquals("POST", record.method)
        assertFalse(record.url.contains("secret123"))
        assertTrue(record.url.contains("token=***"))
    }

    @Test
    fun nonLoopbackWithoutConfirmationOrToken_isRejected() {
        val bridge = YuCaptureBridge(FakeProbe(true), FakeTransport(), FakeConfigStore())

        val unconfirmed = bridge.updateConfig("http://10.0.0.1:18765", "", false)
        assertEquals(YuCaptureErrorCode.INVALID_ARGUMENT, unconfirmed.code)

        val confirmedWithoutToken = bridge.updateConfig("http://10.0.0.1:18765", "", true)
        assertEquals(YuCaptureErrorCode.PERMISSION_DENIED, confirmedWithoutToken.code)

        val valid = bridge.updateConfig("http://10.0.0.1:18765", "secret", true)
        assertTrue(valid.ok)
    }

    @Test
    fun importHar_parsesSummariesAndMasksTokens() {
        val bridge = YuCaptureBridge(FakeProbe(true), FakeTransport(), FakeConfigStore())
        val har = """
            {"log":{"entries":[{"request":{"method":"GET","url":"https://x.test/a?api_key=abc"},"response":{"status":200}}]}}
        """.trimIndent()

        val result = bridge.importRecords(har, "sample.har")

        assertTrue(result.ok)
        val record = requireNotNull(result.data).records.single()
        assertEquals("GET", record.method)
        assertFalse(record.url.contains("abc"))
        assertTrue(record.url.contains("api_key=***"))
    }
}
