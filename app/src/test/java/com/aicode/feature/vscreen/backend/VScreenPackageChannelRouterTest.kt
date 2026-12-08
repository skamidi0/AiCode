package com.aicode.feature.vscreen.backend

import com.aicode.feature.vscreen.domain.VScreenPackageAction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenPackageChannelRouterTest {

    private val system = mockk<SystemInstallerChannel>()
    private val shizuku = mockk<ShizukuShellChannel>()
    private val root = mockk<RootShellChannel>()
    private val router = VScreenPackageChannelRouter(system, shizuku, root)

    private val request = VScreenChannelRequest(
        action = VScreenPackageAction.UNINSTALL_PACKAGE,
        packageName = "com.example.app",
        vscreenDisplayId = 1
    )

    private fun available(channel: VScreenPackageChannel, result: VScreenChannelResult) {
        coEvery { channel.isAvailable(any()) } returns true
        coEvery { channel.execute(any()) } returns result
    }

    @Test
    fun `auto prefers root over shizuku over system`() = runTest {
        available(root, VScreenChannelResult.Started(VScreenPackageBackend.ROOT_SHELL))
        available(shizuku, VScreenChannelResult.Started(VScreenPackageBackend.SHIZUKU_SHELL))
        available(system, VScreenChannelResult.Started(VScreenPackageBackend.SYSTEM_INSTALLER))

        val result = router.dispatch(request, VScreenChannelStrategy.AUTO)
        assertTrue(result is VScreenChannelResult.Started)
        assertEquals(VScreenPackageBackend.ROOT_SHELL, (result as VScreenChannelResult.Started).backend)
        coVerify(exactly = 1) { root.execute(any()) }
        coVerify(exactly = 0) { shizuku.execute(any()) }
    }

    @Test
    fun `auto falls back to shizuku when root unavailable`() = runTest {
        coEvery { root.isAvailable(any()) } returns false
        available(shizuku, VScreenChannelResult.Started(VScreenPackageBackend.SHIZUKU_SHELL))
        available(system, VScreenChannelResult.Started(VScreenPackageBackend.SYSTEM_INSTALLER))

        val result = router.dispatch(request, VScreenChannelStrategy.AUTO)
        assertEquals(VScreenPackageBackend.SHIZUKU_SHELL, (result as VScreenChannelResult.Started).backend)
        coVerify(exactly = 1) { shizuku.execute(any()) }
        coVerify(exactly = 0) { system.execute(any()) }
    }

    @Test
    fun `explicit strategy does not fall back to other channels`() = runTest {
        available(root, VScreenChannelResult.Started(VScreenPackageBackend.ROOT_SHELL))
        available(shizuku, VScreenChannelResult.Started(VScreenPackageBackend.SHIZUKU_SHELL))

        val result = router.dispatch(request, VScreenChannelStrategy.SHIZUKU)
        assertEquals(VScreenPackageBackend.SHIZUKU_SHELL, (result as VScreenChannelResult.Started).backend)
        coVerify(exactly = 0) { root.execute(any()) }
    }

    @Test
    fun `all unavailable returns unavailable rather than fake success`() = runTest {
        coEvery { root.isAvailable(any()) } returns false
        coEvery { shizuku.isAvailable(any()) } returns false
        coEvery { system.isAvailable(any()) } returns false

        val result = router.dispatch(request, VScreenChannelStrategy.AUTO)
        assertTrue(result is VScreenChannelResult.Unavailable)
    }

    @Test
    fun `explicit unavailable channel reports unavailable`() = runTest {
        coEvery { root.isAvailable(any()) } returns false

        val result = router.dispatch(request, VScreenChannelStrategy.ROOT)
        assertTrue(result is VScreenChannelResult.Unavailable)
        coVerify(exactly = 0) { root.execute(any()) }
    }
}
