package com.aicode.feature.vscreen.tool

import android.content.Context
import android.content.pm.PackageManager
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.vscreen.backend.ApkCacheManager
import com.aicode.feature.vscreen.backend.VScreenChannelResult
import com.aicode.feature.vscreen.backend.VScreenChannelStrategy
import com.aicode.feature.vscreen.backend.VScreenPackageBackend
import com.aicode.feature.vscreen.backend.VScreenPackageChannelRouter
import com.aicode.feature.vscreen.backend.VScreenPackageTaskStore
import com.aicode.feature.vscreen.data.VScreenSettings
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import com.aicode.feature.vscreen.domain.VScreenPackageTaskStatus
import com.aicode.feature.vscreen.domain.VScreenSessionManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VScreenPackageToolTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var permissionManager: ToolPermissionManager
    private lateinit var settingsRepository: VScreenSettingsRepository
    private lateinit var router: VScreenPackageChannelRouter
    private lateinit var taskStore: VScreenPackageTaskStore
    private lateinit var apkCacheManager: ApkCacheManager
    private lateinit var sessionManager: VScreenSessionManager
    private lateinit var context: Context
    private lateinit var packageManager: PackageManager
    private lateinit var tool: VScreenPackageTool

    @Before
    fun setUp() {
        permissionManager = mockk()
        settingsRepository = mockk()
        router = mockk()
        context = mockk()
        taskStore = VScreenPackageTaskStore(context)
        apkCacheManager = mockk()
        sessionManager = mockk(relaxed = true)
        packageManager = mockk()

        every { context.packageManager } returns packageManager
        every { packageManager.getPackageInfo(any(), any()) } returns mockk()
        every { packageManager.getPackageArchiveInfo(any(), any()) } returns null
        every { settingsRepository.snapshot } returns VScreenSettings()
        every { settingsRepository.isPackageDenied(any()) } returns false
        coEvery { settingsRepository.addDenyPackage(any()) } just Runs
        coEvery { settingsRepository.removeDenyPackage(any()) } just Runs
        coEvery { settingsRepository.addAllowPackage(any()) } just Runs
        every { router.mapPreference(any()) } returns VScreenChannelStrategy.AUTO

        tool = VScreenPackageTool(context, permissionManager, settingsRepository, router, taskStore, apkCacheManager, sessionManager)
    }

    private fun installArgs(vararg extra: Pair<String, JsonElement>): Map<String, JsonElement> =
        mapOf(
            "action" to JsonPrimitive(VScreenPackageTool.ACTION_INSTALL),
            "apk_path" to JsonPrimitive("/tmp/app.apk"),
            *extra
        )

    private fun uninstallArgs(pkg: String, vararg extra: Pair<String, JsonElement>): Map<String, JsonElement> =
        mapOf(
            "action" to JsonPrimitive(VScreenPackageTool.ACTION_UNINSTALL),
            "package_name" to JsonPrimitive(pkg),
            *extra
        )

    // ── 拒绝路径 ────────────────────────────────────────────────────

    @Test
    fun `rejected install returns USER_REJECTED and dispatches nothing`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.REJECT
        val staged = temporaryFolder.newFile("app.apk")
        every { apkCacheManager.stage(any()) } returns staged

        val result = tool.execute(installArgs())

        assertTrue(result is com.aicode.feature.agent.domain.tool.ToolResult.Error)
        assertEquals("USER_REJECTED", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        coVerify(exactly = 0) { router.dispatch(any(), any()) }
        verify { apkCacheManager.cleanup(staged) }

        val task = taskStore.listAll().first()
        assertEquals(VScreenPackageTaskStatus.REJECTED, task.status)
        assertTrue(taskStore.auditSnapshot().any { it.phase == "REJECTED" })
    }

    @Test
    fun `rejected uninstall returns USER_REJECTED without command dispatch`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.REJECT

        val result = tool.execute(uninstallArgs("com.example.app"))

        assertEquals("USER_REJECTED", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        coVerify(exactly = 0) { router.dispatch(any(), any()) }
        assertEquals(VScreenPackageTaskStatus.REJECTED, taskStore.listAll().first().status)
    }

    @Test
    fun `approval request never remembers permission pattern`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.ALWAYS
        val staged = temporaryFolder.newFile("app.apk")
        every { apkCacheManager.stage(any()) } returns staged
        coEvery { router.dispatch(any(), any()) } returns startedResult()

        tool.execute(installArgs())

        val requestSlot = slot<com.aicode.feature.agent.domain.tool.PendingToolPermission>()
        verify { permissionManager.awaitApproval(capture(requestSlot)) }
        assertTrue(requestSlot.captured.rememberablePatterns.isEmpty())
    }

    // ── 保护名单 / 参数校验 ─────────────────────────────────────────

    @Test
    fun `protected package uninstall blocked before approval`() = runTest {
        val result = tool.execute(uninstallArgs("com.aicode"))

        assertEquals("PACKAGE_PROTECTED", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        coVerify(exactly = 0) { permissionManager.awaitApproval(any()) }
        coVerify(exactly = 0) { router.dispatch(any(), any()) }
    }

    @Test
    fun `malformed package name returns PACKAGE_INVALID`() = runTest {
        val result = tool.execute(uninstallArgs("not-a-package"))

        assertEquals("PACKAGE_INVALID", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        coVerify(exactly = 0) { permissionManager.awaitApproval(any()) }
    }

    @Test
    fun `install missing apk source returns PACKAGE_INVALID`() = runTest {
        val result = tool.execute(mapOf("action" to JsonPrimitive(VScreenPackageTool.ACTION_INSTALL)))

        assertEquals("PACKAGE_INVALID", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        verify(exactly = 0) { apkCacheManager.stage(any()) }
    }

    // ── 审批通过后的通道分发 ────────────────────────────────────────

    @Test
    fun `approved install dispatches and retains staged apk for installer`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.ONCE
        val staged = temporaryFolder.newFile("app.apk")
        every { apkCacheManager.stage(any()) } returns staged
        coEvery { router.dispatch(any(), any()) } returns startedResult()

        val result = tool.execute(installArgs())

        assertTrue(result is com.aicode.feature.agent.domain.tool.ToolResult.Success)
        coVerify(exactly = 1) { router.dispatch(any(), VScreenChannelStrategy.AUTO) }
        // 系统安装器界面确认前缓存 APK 保留；Shell 成功 / 失败 / 拒绝时才清理。
        verify(exactly = 0) { apkCacheManager.cleanup(any()) }
        assertEquals(VScreenPackageTaskStatus.INSTALLING, taskStore.listAll().first().status)
    }

    @Test
    fun `approved uninstall failed channel maps uninstall failure code`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.ONCE
        coEvery {
            router.dispatch(any(), any())
        } returns VScreenChannelResult.Failed(
            VScreenPackageBackend.SHIZUKU_SHELL,
            "UNINSTALL_FAILED",
            "exit 1"
        )

        val result = tool.execute(uninstallArgs("com.example.app"))

        assertEquals("UNINSTALL_FAILED", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        assertEquals(VScreenPackageTaskStatus.FAILED, taskStore.listAll().first().status)
    }

    @Test
    fun `unavailable channel returns CAPABILITY_UNAVAILABLE and cleans staged apk`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.ONCE
        val staged = temporaryFolder.newFile("app.apk")
        every { apkCacheManager.stage(any()) } returns staged
        coEvery {
            router.dispatch(any(), any())
        } returns VScreenChannelResult.Unavailable(VScreenPackageBackend.ROOT_SHELL, "root not ready")

        val result = tool.execute(installArgs())

        assertEquals("CAPABILITY_UNAVAILABLE", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        verify { apkCacheManager.cleanup(staged) }
    }

    @Test
    fun `install failed channel cleans staged apk`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.ONCE
        val staged = temporaryFolder.newFile("app.apk")
        every { apkCacheManager.stage(any()) } returns staged
        coEvery {
            router.dispatch(any(), any())
        } returns VScreenChannelResult.Failed(VScreenPackageBackend.ROOT_SHELL, "INSTALL_FAILED", "exit 1")

        tool.execute(installArgs())

        verify { apkCacheManager.cleanup(staged) }
    }

    // ── 黑白名单 ────────────────────────────────────────────────────

    @Test
    fun `block package writes deny list`() = runTest {
        val result = tool.execute(
            mapOf(
                "action" to JsonPrimitive(VScreenPackageTool.ACTION_BLOCK),
                "package_name" to JsonPrimitive("com.example.app")
            )
        )
        assertTrue(result is com.aicode.feature.agent.domain.tool.ToolResult.Success)
        coVerify { settingsRepository.addDenyPackage("com.example.app") }
    }

    @Test
    fun `allow package removes deny and adds allow`() = runTest {
        tool.execute(
            mapOf(
                "action" to JsonPrimitive(VScreenPackageTool.ACTION_ALLOW),
                "package_name" to JsonPrimitive("com.example.app")
            )
        )
        coVerify { settingsRepository.removeDenyPackage("com.example.app") }
        coVerify { settingsRepository.addAllowPackage("com.example.app") }
    }

    @Test
    fun `protected package cannot be blocked`() = runTest {
        val result = tool.execute(
            mapOf(
                "action" to JsonPrimitive(VScreenPackageTool.ACTION_BLOCK),
                "package_name" to JsonPrimitive("com.android.phone")
            )
        )
        assertEquals("PACKAGE_PROTECTED", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
        coVerify(exactly = 0) { settingsRepository.addDenyPackage(any()) }
    }

    // ── 任务状态查询 ─────────────────────────────────────────────────

    @Test
    fun `unknown task id returns TASK_NOT_FOUND`() = runTest {
        val result = tool.execute(
            mapOf(
                "action" to JsonPrimitive(VScreenPackageTool.ACTION_TASK_STATUS),
                "task_id" to JsonPrimitive("missing-id")
            )
        )
        assertEquals("TASK_NOT_FOUND", (result as com.aicode.feature.agent.domain.tool.ToolResult.Error).code)
    }

    @Test
    fun `status query returns recorded task state`() = runTest {
        coEvery { permissionManager.awaitApproval(any()) } returns PermissionChoice.ONCE
        val staged = temporaryFolder.newFile("app.apk")
        every { apkCacheManager.stage(any()) } returns staged
        coEvery { router.dispatch(any(), any()) } returns startedResult()

        tool.execute(installArgs())
        val taskId = taskStore.listAll().first().taskId

        val result = tool.execute(
            mapOf(
                "action" to JsonPrimitive(VScreenPackageTool.ACTION_TASK_STATUS),
                "task_id" to JsonPrimitive(taskId)
            )
        )
        assertTrue(result is com.aicode.feature.agent.domain.tool.ToolResult.Success)
        val data = (result as com.aicode.feature.agent.domain.tool.ToolResult.Success).data as kotlinx.serialization.json.JsonObject
        assertEquals(taskId, data["task_id"]?.jsonPrimitive?.contentOrNull)
        assertNull(taskStore.get("missing"))
    }

    private fun startedResult(): VScreenChannelResult =
        VScreenChannelResult.Started(VScreenPackageBackend.SYSTEM_INSTALLER, "started on vscreen")
}
