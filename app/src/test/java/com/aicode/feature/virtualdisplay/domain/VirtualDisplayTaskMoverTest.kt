package com.aicode.feature.virtualdisplay.domain

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VirtualDisplayTaskMoverTest {
    @Test
    fun selectsVisibleMatchingPackageFirstOnSameVirtualDisplay() {
        val candidates = listOf(
            VirtualDisplayTaskMover.TaskCandidate(taskId = 20, displayId = 5, packageName = "com.example.app", visible = false),
            VirtualDisplayTaskMover.TaskCandidate(taskId = 10, displayId = 5, packageName = "com.example.app", visible = true),
            VirtualDisplayTaskMover.TaskCandidate(taskId = 30, displayId = Display.DEFAULT_DISPLAY, packageName = "com.example.app", visible = true)
        )
        val selected = VirtualDisplayTaskMover.selectTaskForMainHandoff(candidates, virtualDisplayId = 5, expectedPackage = "com.example.app")
        assertEquals(10, selected?.taskId)
    }

    @Test
    fun fallsBackToVisibleThenPackageThenFirstCandidate() {
        val candidates = listOf(
            VirtualDisplayTaskMover.TaskCandidate(4, 6, "com.other.app", visible = false),
            VirtualDisplayTaskMover.TaskCandidate(3, 6, "com.example.app", visible = false),
            VirtualDisplayTaskMover.TaskCandidate(2, 6, "com.other.app", visible = true)
        )
        assertEquals(2, VirtualDisplayTaskMover.selectTaskForMainHandoff(candidates, 6, "com.example.app")?.taskId)

        val packageOnly = listOf(
            VirtualDisplayTaskMover.TaskCandidate(5, 7, "com.other.app", visible = false),
            VirtualDisplayTaskMover.TaskCandidate(6, 7, "com.example.app", visible = false)
        )
        assertEquals(6, VirtualDisplayTaskMover.selectTaskForMainHandoff(packageOnly, 7, "com.example.app")?.taskId)
    }

    @Test
    fun rejectsDefaultDisplayAndEmptyCandidateSet() {
        assertNull(
            VirtualDisplayTaskMover.selectTaskForMainHandoff(
                listOf(VirtualDisplayTaskMover.TaskCandidate(1, Display.DEFAULT_DISPLAY, "com.example.app")),
                Display.DEFAULT_DISPLAY,
                "com.example.app"
            )
        )
        assertNull(
            VirtualDisplayTaskMover.selectTaskForMainHandoff(emptyList(), 8, "com.example.app")
        )
    }

    @Test
    fun missingActivityCandidateIsNotEligibleForHandoff() {
        val candidates = listOf(
            VirtualDisplayTaskMover.TaskCandidate(9, 9, "com.example.app", hasRunningActivity = false)
        )
        assertNull(VirtualDisplayTaskMover.selectTaskForMainHandoff(candidates, 9, "com.example.app"))
    }

    @Test
    fun atmNullAndInvalidDisplayReturnExplicitErrorCodes() {
        assertEquals("INVALID_DISPLAY_ID", VirtualDisplayTaskMover.moveVirtualTaskToMainDisplay(null, Display.DEFAULT_DISPLAY, "com.example.app").code)
        assertEquals("ATM_UNAVAILABLE", VirtualDisplayTaskMover.moveVirtualTaskToMainDisplay(null, 10, "com.example.app").code)
    }
}
