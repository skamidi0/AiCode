package com.aicode.feature.vscreen.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenLandingPolicyTest {

    private fun task(taskId: Int, displayId: Int, topPackage: String? = null) =
        VScreenTaskLanding(taskId, displayId, topPackage, null)

    @Test
    fun `empty task list cannot be judged as successful landing`() {
        assertEquals(
            VScreenLandingVerdict.EMPTY,
            VScreenLandingPolicy.evaluate(emptyList(), targetDisplayId = 5)
        )
    }

    @Test
    fun `all tasks on secondary display are accepted`() {
        val tasks = listOf(task(1, 5), task(2, 5))
        assertEquals(
            VScreenLandingVerdict.ALL_ON_TARGET,
            VScreenLandingPolicy.evaluate(tasks, targetDisplayId = 5)
        )
    }

    @Test
    fun `task on main display is reported as moved to main screen`() {
        val tasks = listOf(task(1, VScreenLandingPolicy.DEFAULT_DISPLAY_ID, "com.example.app"))
        assertEquals(
            VScreenLandingVerdict.ON_MAIN_DISPLAY,
            VScreenLandingPolicy.evaluate(tasks, targetDisplayId = 5)
        )
    }

    @Test
    fun `tasks split across main and secondary display are mixed`() {
        val tasks = listOf(task(1, 5), task(2, 0))
        assertEquals(
            VScreenLandingVerdict.MIXED_DISPLAYS,
            VScreenLandingPolicy.evaluate(tasks, targetDisplayId = 5)
        )
    }

    @Test
    fun `package name format validation rejects malformed names`() {
        assertTrue(VScreenLandingPolicy.isValidPackageName("com.example.app"))
        assertFalse(VScreenLandingPolicy.isValidPackageName("com..example"))
        assertFalse(VScreenLandingPolicy.isValidPackageName(".com.example"))
        assertFalse(VScreenLandingPolicy.isValidPackageName("com.example."))
        assertFalse(VScreenLandingPolicy.isValidPackageName("com example"))
        assertFalse(VScreenLandingPolicy.isValidPackageName(null))
    }

    @Test
    fun `protected packages are never allowed`() {
        assertFalse(
            VScreenLandingPolicy.packageAllowed(
                packageName = "com.android.systemui",
                deniedPackages = emptySet(),
                allowPackages = emptySet()
            )
        )
    }

    @Test
    fun `denied package blocked and allow list overrides deny list`() {
        assertFalse(
            VScreenLandingPolicy.packageAllowed(
                packageName = "com.example.blocked",
                deniedPackages = setOf("com.example.blocked"),
                allowPackages = emptySet()
            )
        )
        assertTrue(
            VScreenLandingPolicy.packageAllowed(
                packageName = "com.example.allowed",
                deniedPackages = setOf("com.example.allowed"),
                allowPackages = setOf("com.example.allowed")
            )
        )
    }

    @Test
    fun `plain third party package is allowed by default`() {
        assertTrue(
            VScreenLandingPolicy.packageAllowed(
                packageName = "com.example.thirdparty",
                deniedPackages = emptySet(),
                allowPackages = emptySet()
            )
        )
    }
}
