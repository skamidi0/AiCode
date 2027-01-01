package com.aicode.feature.smali

import com.aicode.feature.smali.domain.ApkInputDetector
import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliPatchException
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkInputDetectorTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var apk: File

    @Before fun setUp() {
        val dex = SmaliTestFixtures.assembleDex(
            SmaliTestFixtures.BAR_SMALI, File(tmp.root, "classes.dex")
        )
        apk = File(tmp.root, "base.apk")
        SmaliTestFixtures.buildApk(apk, mapOf("classes.dex" to dex.readBytes()))
    }

    @Test fun validApk_detectsDex() {
        val info = ApkInputDetector.detect(apk)
        assertEquals(listOf("classes.dex"), info.dexEntries)
    }

    @Test fun missingFile_throwsNotFound() {
        val ex = runCatching { ApkInputDetector.detect(File(tmp.root, "nope.apk")) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.APK_NOT_FOUND, (ex as SmaliPatchException).code)
    }

    @Test fun emptyFile_throwsReadFailed() {
        val empty = File(tmp.root, "empty.apk").apply { writeBytes(ByteArray(0)) }
        val ex = runCatching { ApkInputDetector.detect(empty) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.APK_READ_FAILED, (ex as SmaliPatchException).code)
    }

    @Test fun nonZip_throwsReadFailed() {
        val text = File(tmp.root, "x.apk").apply { writeText("this is not a zip") }
        val ex = runCatching { ApkInputDetector.detect(text) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.APK_READ_FAILED, (ex as SmaliPatchException).code)
    }

    @Test fun aab_unsupported() {
        val aab = SmaliTestFixtures.writeAab(File(tmp.root, "app.aab"))
        val ex = runCatching { ApkInputDetector.detect(aab) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.UNSUPPORTED_INPUT, (ex as SmaliPatchException).code)
        assertTrue(ex.message!!.contains("AAB"))
    }

    @Test fun cdex_unsupported() {
        val cdex = SmaliTestFixtures.writeCdex(File(tmp.root, "cdex.apk"))
        val ex = runCatching { ApkInputDetector.detect(cdex) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.UNSUPPORTED_INPUT, (ex as SmaliPatchException).code)
        assertTrue(ex.message!!.contains("compact dex"))
    }

    @Test fun splitManifest_unsupported() {
        val splitApk = File(tmp.root, "split.apk")
        ZipOutputStream(splitApk.outputStream()).use { zos ->
            val manifest = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example">
                    <meta-data android:name="com.android.vending.splits" android:value="base.apk"/>
                </manifest>
            """.trimIndent()
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(manifest.toByteArray())
            zos.closeEntry()
            val dex = SmaliTestFixtures.assembleDex(
                SmaliTestFixtures.BAR_SMALI, File(tmp.root, "c.dex")
            )
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(dex.readBytes())
            zos.closeEntry()
        }
        val ex = runCatching { ApkInputDetector.detect(splitApk) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.UNSUPPORTED_INPUT, (ex as SmaliPatchException).code)
        assertTrue(ex.message!!.contains("split"))
    }

    private fun assertTrue(v: Boolean) = org.junit.Assert.assertTrue(v)
}
