package com.aicode.feature.dexforge.domain

import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import io.mockk.coVerify
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DexForgeFridaEngineTest {

    @Before
    fun mockPrivilegedGuard() {
        mockkObject(PrivilegedCommandGuard)
    }

    @After
    fun unmockPrivilegedGuard() {
        unmockkObject(PrivilegedCommandGuard)
    }

    @Test
    fun firstExistingChecksLocalFilesWithoutShell() {
        val tempDir = Files.createTempDirectory("dexforge-first-existing").toFile()
        tempDir.deleteOnExit()
        val existing = File(tempDir, "frida-server").apply {
            createNewFile()
            deleteOnExit()
        }
        val missing = File(tempDir, "frida")

        val result = DexForgeFridaEngine.firstExisting(
            listOf(
                "  ",
                "relative/frida-server",
                missing.absolutePath,
                existing.absolutePath
            )
        )

        assertEquals(existing.absolutePath, result)
        DexForgeFridaEngine.discoverInstalledBinaries()
        coVerify(exactly = 0) {
            PrivilegedCommandGuard.runShell(
                action = any(),
                command = any(),
                timeoutMs = any(),
                pkg = any(),
                description = any()
            )
        }
    }

    @Test
    fun firstExistingReturnsBlankWhenNoAbsoluteLocalFileExists() {
        val tempDir = Files.createTempDirectory("dexforge-first-existing-missing").toFile()
        tempDir.deleteOnExit()

        val result = DexForgeFridaEngine.firstExisting(
            listOf(
                "relative/frida-server",
                File(tempDir, "missing").absolutePath
            )
        )

        assertTrue(result.isBlank())
        coVerify(exactly = 0) {
            PrivilegedCommandGuard.runShell(
                action = any(),
                command = any(),
                timeoutMs = any(),
                pkg = any(),
                description = any()
            )
        }
    }
}
