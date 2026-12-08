package com.aicode.feature.vscreen.backend

import com.aicode.feature.vscreen.domain.VScreenPackageAction
import com.aicode.feature.vscreen.domain.VScreenPackageTaskStatus
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenPackageTaskStoreTest {

    private val store = VScreenPackageTaskStore(mockk())

    @Test
    fun `pending task starts in approval required state`() {
        val task = store.createPending(
            taskId = "t1",
            action = VScreenPackageAction.UNINSTALL_PACKAGE,
            packageName = "com.example.app",
            packageLabel = "app",
            source = "",
            backend = "SHIZUKU_SHELL",
            reason = "test",
            sessionId = "s1"
        )
        assertEquals(VScreenPackageTaskStatus.APPROVAL_REQUIRED, task.status)
        assertFalse(task.approved)
        assertTrue(store.auditSnapshot().any { it.phase == "REQUESTED" && it.taskId == "t1" })
    }

    @Test
    fun `rejected task records rejection audit without approval flag`() {
        store.createPending(
            taskId = "t2",
            action = VScreenPackageAction.INSTALL_APK,
            packageName = "com.example.app",
            packageLabel = "app",
            source = "/tmp/app.apk",
            backend = "SYSTEM_INSTALLER",
            reason = "",
            sessionId = "s1"
        )
        store.markRejected("t2", "s1")

        val task = store.get("t2")
        assertNotNull(task)
        assertEquals(VScreenPackageTaskStatus.REJECTED, task!!.status)
        assertFalse(task.approved)
        assertEquals("USER_REJECTED", task.errorMessage)
        assertTrue(store.auditSnapshot().any { it.phase == "REJECTED" && it.errorCode == "USER_REJECTED" })
    }

    @Test
    fun `approved install transitions installing then succeeded`() {
        store.createPending(
            taskId = "t3",
            action = VScreenPackageAction.INSTALL_APK,
            packageName = "com.example.app",
            packageLabel = "app",
            source = "/tmp/app.apk",
            backend = "ROOT_SHELL",
            reason = "",
            sessionId = ""
        )
        store.markApproved("t3", VScreenPackageTaskStatus.INSTALLING)
        store.markStarted("t3", "ROOT_SHELL", "started")
        assertEquals(VScreenPackageTaskStatus.INSTALLING, store.get("t3")!!.status)
        store.markFinished("t3", succeeded = true, errorCode = null, detail = "ok")
        assertEquals(VScreenPackageTaskStatus.SUCCEEDED, store.get("t3")!!.status)
        assertNotNull(store.get("t3")!!.finishedAt)
    }

    @Test
    fun `failed transition keeps error code and audit entry`() {
        store.createPending(
            taskId = "t4",
            action = VScreenPackageAction.UNINSTALL_PACKAGE,
            packageName = "com.example.app",
            packageLabel = "app",
            source = "",
            backend = "SHIZUKU_SHELL",
            reason = "",
            sessionId = ""
        )
        store.markApproved("t4", VScreenPackageTaskStatus.UNINSTALLING)
        store.markFinished("t4", succeeded = false, errorCode = "UNINSTALL_FAILED", detail = "exit 1")
        val task = store.get("t4")!!
        assertEquals(VScreenPackageTaskStatus.FAILED, task.status)
        assertEquals("UNINSTALL_FAILED", task.errorMessage)
        assertTrue(store.auditSnapshot().any { it.phase == "FAILED" && it.errorCode == "UNINSTALL_FAILED" })
    }

    @Test
    fun `unknown task lookup returns null`() {
        assertNull(store.get("missing"))
    }
}
