package com.aicode.feature.vscreen.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellCommandBuilderTest {

    @Test
    fun `install command uses fixed pm flags and absolute path`() {
        val command = ShellCommandBuilder.installCommand("/data/local/tmp/app.apk")
        assertEquals("pm install -r -d --user 0 '/data/local/tmp/app.apk'", command)
    }

    @Test
    fun `uninstall command targets user 0 package`() {
        val command = ShellCommandBuilder.uninstallCommand("com.example.app")
        assertEquals("pm uninstall --user 0 'com.example.app'", command)
    }

    @Test
    fun `shell injection characters are rejected by path validator`() {
        assertFalse(ShellCommandBuilder.isValidApkPath("/data/local/tmp/app; rm -rf /"))
        assertFalse(ShellCommandBuilder.isValidApkPath("/data/local/tmp/app`id`.apk"))
        assertFalse(ShellCommandBuilder.isValidApkPath("/data/local/tmp/../secret.apk"))
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.installCommand("/data/local/tmp/app;id.apk")
        }
    }

    @Test
    fun `invalid package name rejected for uninstall command`() {
        assertFalse(ShellCommandBuilder.isValidPackageName("not-a-package"))
        assertFalse(ShellCommandBuilder.isValidPackageName(""))
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.uninstallCommand("com.example;rm -rf /")
        }
    }

    @Test
    fun `valid package name passes validator`() {
        assertTrue(ShellCommandBuilder.isValidPackageName("com.example.app"))
        assertTrue(ShellCommandBuilder.isValidPackageName("com_example.App_1"))
    }
}
