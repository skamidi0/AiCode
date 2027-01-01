package com.aicode.feature.smali

import com.aicode.feature.loghunter.data.SelfSignedCert
import com.aicode.feature.smali.domain.SmaliApkSigner
import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliPatchException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class SmaliApkSignerTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var unsigned: File
    private lateinit var signed: File
    private val keyPair by lazy { SelfSignedCert.ensure(tmp.root) }

    @Before fun setUp() {
        unsigned = File(tmp.root, "unsigned.apk")
        // 生产链路中 AlignedApkPacker 会先剥离旧 v1 签名条目再交给 SmaliApkSigner；
        // 这里不写入伪造的 META-INF/CERT.RSA，避免 apksig 解析非法证书。
        SmaliTestFixtures.buildApk(
            unsigned,
            dexEntries = mapOf("classes.dex" to "dex-bytes".toByteArray()),
            includeOldSignature = false
        )
        signed = File(tmp.root, "signed.apk")
        SmaliApkSigner.sign(unsigned, signed, keyPair.first, keyPair.second)
    }

    @Test fun sign_thenVerify_passes() {
        assertTrue(signed.exists() && signed.length() > 0)
        val result = SmaliApkSigner.verify(signed)
        assertTrue("errors=${result.errors}", result.verified)
        assertTrue("v1=${result.v1} v2=${result.v2}", result.v1 || result.v2)
    }

    @Test fun verifyOrThrow_doesNotThrowOnValid() {
        SmaliApkSigner.verifyOrThrow(signed)
    }

    @Test fun tamperedEntry_verificationFails() {
        val tampered = File(tmp.root, "tampered.apk")
        ZipFile(signed).use { zf ->
            ZipOutputStream(tampered.outputStream()).use { zos ->
                zf.entries().asSequence().forEach { e ->
                    val bytes = zf.getInputStream(e).readBytes()
                    val replaced = if (e.name == "classes.dex") "tampered".toByteArray() else bytes
                    val ne = ZipEntry(e.name)
                    ne.method = e.method
                    if (e.method == ZipEntry.STORED) {
                        ne.size = replaced.size.toLong()
                        ne.compressedSize = replaced.size.toLong()
                        ne.crc = java.util.zip.CRC32().apply { update(replaced) }.value
                    }
                    zos.putNextEntry(ne)
                    zos.write(replaced)
                    zos.closeEntry()
                }
            }
        }
        val result = SmaliApkSigner.verify(tampered)
        assertFalse("篡改后不应通过验证: ${result.errors}", result.verified)
    }

    @Test fun sign_emptyChain_throwsSignFailedAndNoOutput() {
        val bad = File(tmp.root, "bad-sign.apk")
        val ex = runCatching {
            SmaliApkSigner.sign(unsigned, bad, keyPair.first, emptyList())
        }.exceptionOrNull()
        assertTrue(ex is SmaliPatchException)
        assertEquals(SmaliErrorCode.SIGN_FAILED, (ex as SmaliPatchException).code)
        assertFalse(bad.exists())
    }
}
