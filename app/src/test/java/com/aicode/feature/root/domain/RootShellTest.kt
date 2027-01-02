package com.aicode.feature.root.domain

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RootShellTest {

    @Test
    fun processStartFailureReturnsStableRootUnavailableResult() = runTest {
        val result = RootShell.executeRootCommand(
            command = "id",
            timeoutMs = 1_000L,
            processStarter = {
                throw IOException("Cannot run program \"su\": error=2, No such file or directory")
            }
        )

        assertEquals(RootShell.ROOT_UNAVAILABLE_EXIT_CODE, result.exitCode)
        assertTrue(result.output.contains(RootShell.ROOT_UNAVAILABLE_MARKER))
        assertTrue(result.output.contains("su not found"))
    }
}
