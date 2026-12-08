package com.aicode.feature.vscreen.backend

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageNameValidatorTest {

    @Test
    fun `valid two-segment package name accepted`() {
        assertTrue(PackageNameValidator.isValid("com.example.app"))
    }

    @Test
    fun `blank null or malformed package name rejected`() {
        assertFalse(PackageNameValidator.isValid(""))
        assertFalse(PackageNameValidator.isValid(null))
        assertFalse(PackageNameValidator.isValid("system"))
        assertFalse(PackageNameValidator.isValid("com..example"))
        assertFalse(PackageNameValidator.isValid(".com.example"))
    }

    @Test
    fun `protected system launcher phone and current app intercepted`() {
        assertTrue(PackageNameValidator.isProtected("com.android.phone"))
        assertTrue(PackageNameValidator.isProtected("com.android.launcher3"))
        assertTrue(PackageNameValidator.isProtected("com.aicode"))
        assertTrue(PackageNameValidator.isProtected(null))
        assertFalse(PackageNameValidator.isProtected("com.example.thirdparty"))
    }
}
