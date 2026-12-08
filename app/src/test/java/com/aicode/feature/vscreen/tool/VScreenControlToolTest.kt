package com.aicode.feature.vscreen.tool

import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.vscreen.data.VScreenSettings
import com.aicode.feature.vscreen.domain.VScreenControlLease
import com.aicode.feature.vscreen.domain.VScreenSessionState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [VScreenControlTool] 单元测试：MockK 只模拟 [VScreenControlGateway] 与设置仓库，
 * 不触碰 Android 系统能力（无 AccessibilityService、无 Display、无 PackageManager）。
 * 覆盖：租约占用拒绝、代际过期拒绝、黑名单/保护名单拦截、参数缺失/越界、动作分发与错误码透传。
 */
class VScreenControlToolTest {

    private lateinit var gateway: VScreenControlGateway
    private lateinit var repository: com.aicode.feature.vscreen.data.VScreenSettingsRepository
    private lateinit var tool: VScreenControlTool

    @Before
    fun setUp() {
        gateway = mockk(relaxed = true)
        repository = mockk(relaxed = true)
        every { gateway.ready } returns true
        every { repository.snapshot } returns VScreenSettings(enabled = true)
        every { repository.isPackageDenied(any()) } returns false
        tool = VScreenControlTool(gateway, repository)
    }

    private fun runningSnapshot(
        lease: VScreenControlLease = VScreenControlLease.AGENT,
        stale: Boolean = false,
        state: VScreenSessionState = VScreenSessionState.RUNNING,
        width: Int = 1080,
        height: Int = 1920
    ): VScreenSessionSnapshot = VScreenSessionSnapshot(
        enabled = true,
        backendReady = true,
        sessionState = state,
        lease = lease,
        generation = 7,
        staleGeneration = stale,
        logicalWidth = width,
        logicalHeight = height,
        frameAvailable = true,
        topPackage = "com.example.host"
    )

    private fun stubSnapshot(snapshot: VScreenSessionSnapshot) {
        coEvery { gateway.snapshot() } returns snapshot
    }

    private fun args(vararg pairs: Pair<String, Any?>): Map<String, JsonPrimitive> =
        pairs.associate { (k, v) ->
            k to when (v) {
                null -> JsonPrimitive("")
                is Boolean -> JsonPrimitive(v)
                is Int -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        }

    private fun asError(result: ToolResult): ToolResult.Error {
        assertTrue("expected error, got $result", result is ToolResult.Error)
        return result as ToolResult.Error
    }

    // ── 状态与就绪 ────────────────────────────────────────────────────────────

    @Test
    fun `status returns session state lease and generation`() = runTest {
        stubSnapshot(runningSnapshot())

        val result = tool.execute(args("action" to "status"))

        assertTrue(result is ToolResult.Success)
        val data = (result as ToolResult.Success).data as kotlinx.serialization.json.JsonObject
        assertEquals("RUNNING", data["sessionState"]!!.jsonPrimitive.content)
        assertEquals("AGENT", data["lease"]!!.jsonPrimitive.content)
        assertEquals(7, data["generation"]!!.jsonPrimitive.intOrNull)
    }

    @Test
    fun `tap rejects when backend not ready`() = runTest {
        stubSnapshot(runningSnapshot().copy(backendReady = false))

        val result = tool.execute(args("action" to "tap", "x" to 100, "y" to 100))

        val error = asError(result)
        assertEquals("SESSION_NOT_READY", error.code)
        coVerify(exactly = 0) { gateway.tap(any(), any()) }
    }

    @Test
    fun `unknown action returns unknown action code`() = runTest {
        val result = tool.execute(args("action" to "explode"))

        val error = asError(result)
        assertEquals("UNKNOWN_ACTION", error.code)
    }

    @Test
    fun `missing action parameter returns parameter missing code`() = runTest {
        val result = tool.execute(emptyMap())

        val error = asError(result)
        assertEquals("PARAMETER_MISSING", error.code)
    }

    // ── 租约隔离 ─────────────────────────────────────────────────────────────

    @Test
    fun `tap rejected while user holds lease`() = runTest {
        stubSnapshot(runningSnapshot(lease = VScreenControlLease.USER))

        val result = tool.execute(args("action" to "tap", "x" to 100, "y" to 100))

        val error = asError(result)
        assertEquals("LEASE_HELD_BY_USER", error.code)
        coVerify(exactly = 0) { gateway.tap(any(), any()) }
    }

    @Test
    fun `open_app rejected while user holds lease`() = runTest {
        stubSnapshot(runningSnapshot(lease = VScreenControlLease.USER))

        val result = tool.execute(args("action" to "open_app", "package_name" to "com.example.app"))

        val error = asError(result)
        assertEquals("LEASE_HELD_BY_USER", error.code)
        coVerify(exactly = 0) { gateway.openApp(any(), any()) }
    }

    @Test
    fun `swipe rejected while user holds lease`() = runTest {
        stubSnapshot(runningSnapshot(lease = VScreenControlLease.USER))

        val result = tool.execute(
            args("action" to "swipe", "x" to 100, "y" to 100, "x2" to 200, "y2" to 300)
        )

        val error = asError(result)
        assertEquals("LEASE_HELD_BY_USER", error.code)
        coVerify(exactly = 0) { gateway.swipe(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `status and screenshot are allowed while user holds lease`() = runTest {
        stubSnapshot(runningSnapshot(lease = VScreenControlLease.USER))
        coEvery { gateway.latestFrame() } returns null

        val status = tool.execute(args("action" to "status"))
        assertTrue(status is ToolResult.Success)

        val shot = tool.execute(args("action" to "screenshot"))
        // 无帧时返回能力错误，而不是租约错误。
        assertEquals("CAPABILITY_UNAVAILABLE", asError(shot).code)
    }

    // ── 代际过期 ──────────────────────────────────────────────────────────────

    @Test
    fun `input rejected when generation stale`() = runTest {
        stubSnapshot(runningSnapshot(stale = true))

        val result = tool.execute(args("action" to "tap", "x" to 100, "y" to 100))

        val error = asError(result)
        assertEquals("GENERATION_STALE", error.code)
        coVerify(exactly = 0) { gateway.tap(any(), any()) }
    }

    // ── 包名单 / 保护名单 ──────────────────────────────────────────────────────

    @Test
    fun `protected package blocked without calling backend`() = runTest {
        stubSnapshot(runningSnapshot())

        val result = tool.execute(args("action" to "open_app", "package_name" to "com.aicode"))

        val error = asError(result)
        assertEquals("PACKAGE_DENIED", error.code)
        coVerify(exactly = 0) { gateway.openApp(any(), any()) }
    }

    @Test
    fun `denied package blocked via repository`() = runTest {
        stubSnapshot(runningSnapshot())
        every { repository.isPackageDenied("com.blacklisted.app") } returns true

        val result = tool.execute(args("action" to "open_app", "package_name" to "com.blacklisted.app"))

        val error = asError(result)
        assertEquals("PACKAGE_DENIED", error.code)
        coVerify(exactly = 0) { gateway.openApp(any(), any()) }
    }

    @Test
    fun `open_app maps launched-on-main-display error code`() = runTest {
        stubSnapshot(runningSnapshot())
        coEvery { gateway.openApp(any(), any()) } returns GatewayResult.Error(
            "应用落在主屏", "LAUNCHED_ON_MAIN_DISPLAY"
        )

        val result = tool.execute(args("action" to "open_app", "package_name" to "com.example.app"))

        val error = asError(result)
        assertEquals("LAUNCHED_ON_MAIN_DISPLAY", error.code)
    }

    // ── 参数校验与坐标边界 ─────────────────────────────────────────────────────

    @Test
    fun `tap missing coordinate returns parameter missing`() = runTest {
        stubSnapshot(runningSnapshot())

        val result = tool.execute(args("action" to "tap", "y" to 100))

        assertEquals("PARAMETER_MISSING", asError(result).code)
        coVerify(exactly = 0) { gateway.tap(any(), any()) }
    }

    @Test
    fun `tap out of range returns coordinate error`() = runTest {
        stubSnapshot(runningSnapshot(width = 1080, height = 1920))

        val result = tool.execute(args("action" to "tap", "x" to 2000, "y" to 100))

        assertEquals("COORDINATE_OUT_OF_RANGE", asError(result).code)
        coVerify(exactly = 0) { gateway.tap(any(), any()) }
    }

    @Test
    fun `swipe endpoint out of range returns coordinate error`() = runTest {
        stubSnapshot(runningSnapshot())

        val result = tool.execute(
            args("action" to "swipe", "x" to 100, "y" to 100, "x2" to -5, "y2" to 300)
        )

        assertEquals("COORDINATE_OUT_OF_RANGE", asError(result).code)
        coVerify(exactly = 0) { gateway.swipe(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `create rejects invalid rotation`() = runTest {
        val result = tool.execute(args("action" to "create", "rotation" to 45))

        assertEquals("PARAMETER_INVALID", asError(result).code)
        coVerify(exactly = 0) { gateway.createSession(any(), any(), any(), any()) }
    }

    @Test
    fun `input_text rejects empty text`() = runTest {
        stubSnapshot(runningSnapshot())

        val result = tool.execute(args("action" to "input_text", "text" to ""))

        assertEquals("PARAMETER_INVALID", asError(result).code)
        coVerify(exactly = 0) { gateway.inputText(any(), any()) }
    }

    @Test
    fun `key_event rejects unsupported keycode`() = runTest {
        stubSnapshot(runningSnapshot())

        val result = tool.execute(args("action" to "key_event", "keycode" to "FOO_BAR"))

        assertEquals("PARAMETER_INVALID", asError(result).code)
        coVerify(exactly = 0) { gateway.keyEvent(any()) }
    }

    // ── 动作分发成功路径 ────────────────────────────────────────────────────────

    @Test
    fun `tap dispatches mapped coordinates to gateway`() = runTest {
        stubSnapshot(runningSnapshot())
        coEvery { gateway.tap(any(), any()) } returns GatewayResult.Success(JsonPrimitive("ok"))

        val result = tool.execute(args("action" to "tap", "x" to 120, "y" to 240))

        assertTrue(result is ToolResult.Success)
        coVerify { gateway.tap(120, 240) }
    }

    @Test
    fun `swipe dispatches duration and endpoints`() = runTest {
        stubSnapshot(runningSnapshot())
        coEvery { gateway.swipe(any(), any(), any(), any(), any()) } returns
            GatewayResult.Success(JsonPrimitive("ok"))

        val result = tool.execute(
            args("action" to "swipe", "x" to 100, "y" to 100, "x2" to 300, "y2" to 400, "duration" to 200)
        )

        assertTrue(result is ToolResult.Success)
        coVerify { gateway.swipe(100, 100, 300, 400, 200) }
    }

    @Test
    fun `long_press dispatches duration`() = runTest {
        stubSnapshot(runningSnapshot())
        coEvery { gateway.longPress(any(), any(), any()) } returns
            GatewayResult.Success(JsonPrimitive("ok"))

        val result = tool.execute(
            args("action" to "long_press", "x" to 80, "y" to 90, "duration" to 600)
        )

        assertTrue(result is ToolResult.Success)
        coVerify { gateway.longPress(80, 90, 600) }
    }

    @Test
    fun `input_text dispatches text and replace flag`() = runTest {
        stubSnapshot(runningSnapshot())
        val textSlot = slot<String>()
        coEvery { gateway.inputText(capture(textSlot), any()) } returns
            GatewayResult.Success(JsonPrimitive("ok"))

        val result = tool.execute(
            args("action" to "input_text", "text" to "hello", "replace" to true)
        )

        assertTrue(result is ToolResult.Success)
        assertEquals("hello", textSlot.captured)
        coVerify { gateway.inputText("hello", true) }
    }

    @Test
    fun `key_event dispatches supported keycode`() = runTest {
        stubSnapshot(runningSnapshot())
        coEvery { gateway.keyEvent(any()) } returns GatewayResult.Success(JsonPrimitive("ok"))

        val result = tool.execute(args("action" to "key_event", "keycode" to "back"))

        assertTrue(result is ToolResult.Success)
        coVerify { gateway.keyEvent("BACK") }
    }

    @Test
    fun `list_apps returns app entries via gateway`() = runTest {
        stubSnapshot(runningSnapshot())
        coEvery { gateway.listApps(any()) } returns GatewayResult.AppList(
            listOf(
                GatewayResult.AppEntry("com.example.app", "Sample", thirdParty = true, denied = false, protected = false)
            )
        )

        val result = tool.execute(args("action" to "list_apps", "third_party_only" to true))

        assertTrue(result is ToolResult.Success)
        val data = (result as ToolResult.Success).data
        assertEquals(1, (data as kotlinx.serialization.json.JsonObject)["count"]!!.jsonPrimitive.intOrNull)
    }

    @Test
    fun `screenshot returns frame metadata and image when available`() = runTest {
        stubSnapshot(runningSnapshot())
        val image = AgentImage(mimeType = "image/png", base64Data = "BASE64", path = "")
        coEvery { gateway.latestFrame() } returns VScreenFrameInfo(
            width = 1080, height = 1920, rotation = 0, frameVersion = 42, capturedAtMs = 1_700L, image = image
        )

        val result = tool.execute(args("action" to "screenshot"))

        assertTrue(result is ToolResult.Success)
        val success = result as ToolResult.Success
        assertEquals(1, success.images.size)
        val data = success.data as kotlinx.serialization.json.JsonObject
        assertEquals(42, data["frameVersion"]!!.jsonPrimitive.intOrNull)
        assertEquals(1080, data["width"]!!.jsonPrimitive.intOrNull)
        assertEquals(1920, data["height"]!!.jsonPrimitive.intOrNull)
    }

    @Test
    fun `read_nodes maps gateway capability error`() = runTest {
        stubSnapshot(runningSnapshot())
        coEvery { gateway.readNodes() } returns GatewayResult.Error(
            "副屏节点树不可用", "CAPABILITY_UNAVAILABLE"
        )

        val result = tool.execute(args("action" to "read_nodes"))

        assertEquals("CAPABILITY_UNAVAILABLE", asError(result).code)
    }

    @Test
    fun `stop and handoff_main dispatch to gateway`() = runTest {
        coEvery { gateway.stopSession() } returns GatewayResult.Success(JsonPrimitive("stopped"))
        coEvery { gateway.handoffMain(any()) } returns GatewayResult.Success(JsonPrimitive("handed"))

        val stop = tool.execute(args("action" to "stop"))
        assertTrue(stop is ToolResult.Success)
        coVerify { gateway.stopSession() }

        val handoff = tool.execute(args("action" to "handoff_main", "reason" to "payment"))
        assertTrue(handoff is ToolResult.Success)
        coVerify { gateway.handoffMain("payment") }
    }

    @Test
    fun `handoff_main missing reason returns parameter missing`() = runTest {
        val result = tool.execute(args("action" to "handoff_main"))

        assertEquals("PARAMETER_MISSING", asError(result).code)
        coVerify(exactly = 0) { gateway.handoffMain(any()) }
    }

    @Test
    fun `takeover dispatches to gateway`() = runTest {
        coEvery { gateway.takeover() } returns GatewayResult.Success(JsonPrimitive("taken"))

        val result = tool.execute(args("action" to "takeover"))

        assertTrue(result is ToolResult.Success)
        coVerify { gateway.takeover() }
    }

    @Test
    fun `availability false when setting disabled`() {
        every { repository.snapshot } returns VScreenSettings(enabled = false)

        assertFalse(tool.isAvailable)
    }
}
