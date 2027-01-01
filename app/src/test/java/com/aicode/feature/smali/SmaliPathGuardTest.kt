package com.aicode.feature.smali

import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliPathGuard
import com.aicode.feature.smali.domain.SmaliPatchException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SmaliPathGuardTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var root: File

    @Before fun setUp() {
        root = tmp.newFolder("root")
    }

    @Test fun withinRoot_ok() {
        val f = File(root, "a/b.apk")
        f.parentFile!!.mkdirs()
        f.createNewFile()
        val resolved = SmaliPathGuard.assertWithin(root, f)
        assertEquals(f.canonicalFile, resolved)
    }

    @Test fun parentEscape_denied() {
        val outside = File(root, "../evil.apk").canonicalFile
        val ex = runCatching { SmaliPathGuard.assertWithin(root, outside) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.PATH_ESCAPE, (ex as SmaliPatchException).code)
    }

    @Test fun absoluteOutside_denied() {
        val outside = File(tmp.root, "other/evil.apk")
        val ex = runCatching { SmaliPathGuard.assertWithin(root, outside) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.PATH_ESCAPE, (ex as SmaliPatchException).code)
    }

    @Test fun symlinkEscape_denied() {
        val link = File(root, "link")
        val target = File(tmp.root, "outside-dir")
        target.mkdirs()
        java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
        val escaped = File(link, "x.apk")
        val ex = runCatching { SmaliPathGuard.assertWithin(root, escaped) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.PATH_ESCAPE, (ex as SmaliPatchException).code)
    }

    @Test fun relativeSmaliPath_rejectsTraversalAndAbsolute() {
        listOf("../x.smali", "a/../../x.smali", "/abs/x.smali", "C:\\x.smali").forEach { bad ->
            val ex = runCatching { SmaliPathGuard.validateRelativeSmaliPath(bad) }.exceptionOrNull()
            assertTrue("should reject $bad", ex is SmaliPatchException)
            assertEquals(SmaliErrorCode.PATH_ESCAPE, (ex as SmaliPatchException).code)
        }
    }

    @Test fun relativeSmaliPath_normalizes() {
        assertEquals("com/foo/Bar.smali", SmaliPathGuard.validateRelativeSmaliPath("com/foo/Bar.smali"))
        assertEquals("com/foo/Bar", SmaliPathGuard.validateRelativeSmaliPath("com/foo/Bar"))
    }

    @Test fun relativeSmaliPath_leadingSlashRejected() {
        val ex = runCatching { SmaliPathGuard.validateRelativeSmaliPath("/com/foo/Bar.smali") }.exceptionOrNull()
        assertEquals(SmaliErrorCode.PATH_ESCAPE, (ex as SmaliPatchException).code)
    }

    @Test fun outputName_rejectsPathSeparatorsAndTraversal() {
        listOf("../x.apk", "a/b.apk", "/tmp/x.apk", "..").forEach { bad ->
            val ex = runCatching {
                SmaliPathGuard.resolveOutputFile(root, "base.apk", bad)
            }.exceptionOrNull()
            assertTrue("should reject $bad", ex is SmaliPatchException)
            assertEquals(SmaliErrorCode.PATH_ESCAPE, (ex as SmaliPatchException).code)
        }
    }

    @Test fun defaultOutputName() {
        assertEquals("base-patched-debug.apk", SmaliPathGuard.defaultOutputName("base.apk"))
        assertEquals("base-patched-debug.apk", SmaliPathGuard.defaultOutputName("base"))
    }

    @Test fun resolveOutputFile_collisionAddsSuffix() {
        val first = SmaliPathGuard.resolveOutputFile(root, "base.apk", null)
        first.createNewFile()
        val second = SmaliPathGuard.resolveOutputFile(root, "base.apk", null)
        assertTrue(second.name.endsWith("(2).apk"))
        second.createNewFile()
        val third = SmaliPathGuard.resolveOutputFile(root, "base.apk", null)
        assertTrue(third.name.endsWith("(3).apk"))
    }

    @Test fun outputName_withoutApkExtension_appended() {
        val f = SmaliPathGuard.resolveOutputFile(root, "base.apk", "custom")
        assertEquals("custom.apk", f.name)
    }
}
