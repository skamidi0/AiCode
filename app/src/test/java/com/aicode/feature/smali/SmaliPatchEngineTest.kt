package com.aicode.feature.smali

import com.aicode.feature.loghunter.data.SelfSignedCert
import com.aicode.feature.smali.domain.PackageSnapshot
import com.aicode.feature.smali.domain.SmaliExporter
import com.aicode.feature.smali.domain.SmaliInputResolver
import com.aicode.feature.smali.domain.SmaliKeyProvider
import com.aicode.feature.smali.domain.SmaliPackageInfoReader
import com.aicode.feature.smali.domain.SmaliPatchEngine
import com.aicode.feature.smali.domain.SmaliPatchRequest
import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliSigningKey
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SmaliPatchEngineTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var filesDir: File
    private lateinit var barDex: ByteArray
    private lateinit var otherDex: ByteArray
    private val keyPair by lazy { SelfSignedCert.ensure(tmp.root) }

    @Before fun setUp() {
        filesDir = tmp.newFolder("files")
        val bar = SmaliTestFixtures.assembleDex(
            SmaliTestFixtures.BAR_SMALI, File(tmp.root, "classes.dex")
        )
        barDex = bar.readBytes()
        val other = SmaliTestFixtures.assembleDex(
            SmaliTestFixtures.OTHER_SMALI, File(tmp.root, "classes2.dex")
        )
        otherDex = other.readBytes()
    }

    private fun engine(
        apk: File,
        exporter: SmaliExporter? = null,
        resolverBlock: ((String, File) -> SmaliInputResolver.Resolved)? = null,
        packageReader: SmaliPackageInfoReader = SmaliPackageInfoReader {
            PackageSnapshot("com.example.app", "1.2.3")
        }
    ): SmaliPatchEngine {
        val resolver = SmaliInputResolver { ref, scratch ->
            resolverBlock?.invoke(ref, scratch)
                ?: SmaliInputResolver.Resolved(apk, apk.name, false)
        }
        val keys = SmaliKeyProvider { SmaliSigningKey(keyPair.first, keyPair.second) }
        return SmaliPatchEngine(
            filesDir = filesDir,
            inputResolver = resolver,
            keyProvider = keys,
            packageReader = packageReader,
            exporter = exporter
        )
    }

    private fun buildSingleApk(): File {
        val apk = File(tmp.root, "base.apk")
        SmaliTestFixtures.buildApk(apk, mapOf("classes.dex" to barDex))
        return apk
    }

    @Test fun success_textReplace_producesSignedApkWithCorrectHashAndChangedFile() = runBlocking {
        val apk = buildSingleApk()
        val req = SmaliPatchRequest(
            action = "patch",
            apk = apk.absolutePath,
            className = "Lcom/foo/Bar;",
            oldText = "const/4 v0, 1",
            newText = "nop\n    const/4 v0, 1"
        )
        val outcome = engine(apk).execute(req)

        assertTrue("message=${outcome.message}", outcome.ok)
        assertEquals("success", outcome.status)
        assertNotNull(outcome.outputApk)
        assertTrue(outcome.outputApk!!.exists())
        assertEquals("classes.dex", outcome.changedFiles.single())
        assertEquals("com.example.app", outcome.packageName)
        assertEquals("1.2.3", outcome.versionName)

        val actualHash = sha256(outcome.outputApk!!)
        assertEquals(actualHash, outcome.sha256)

        // 产物 dex 已变化且可被 dexlib2 解析
        val outDex = SmaliTestFixtures.readEntry(outcome.outputApk!!, "classes.dex")
        assertFalse(outDex.contentEquals(barDex))
        val parsed = org.jf.dexlib2.DexFileFactory.loadDexFile(
            File(tmp.root, "out.dex").apply { writeBytes(outDex) },
            org.jf.dexlib2.Opcodes.forApi(28)
        )
        val method = parsed.classes.first { it.type == "Lcom/foo/Bar;" }
            .methods.first { it.name == "onButtonClick" }
        val names = method.implementation!!.instructions.map { it.opcode.name }
        assertTrue("应包含 nop: $names", names.any { it.contains("NOP") })
    }

    @Test fun success_methodReplace_andExporterUri() = runBlocking {
        val apk = buildSingleApk()
        val exporter = SmaliExporter { _, name ->
            SmaliExporter.Exported("/fake/Download/$name", "content://media/1")
        }
        val req = SmaliPatchRequest(
            action = "patch",
            apk = "content://fake",
            smaliPath = "com/foo/Bar.smali",
            methodName = "onButtonClick",
            methodSignature = "(Landroid/view/View;)V",
            newText = "nop\n    return-void",
            outputName = "my-patched"
        )
        val outcome = engine(apk, exporter = exporter).execute(req)
        assertTrue(outcome.ok)
        assertEquals("content://media/1", outcome.outputUri)
        // outputName 经 normalizeOutputName 补 .apk 后缀后传给导出器，导出路径沿用该名。
        assertEquals("/fake/Download/my-patched.apk", outcome.outputApk!!.absolutePath)
        assertTrue(outcome.outputApk!!.name.startsWith("my-patched"))
    }

    @Test fun multiDex_onlyTargetDexChanged_othersByteIdentical() = runBlocking {
        val apk = File(tmp.root, "multi.apk")
        SmaliTestFixtures.buildApk(
            apk, mapOf("classes.dex" to barDex, "classes2.dex" to otherDex)
        )
        val req = SmaliPatchRequest(
            action = "patch", apk = apk.absolutePath,
            className = "Lcom/foo/Other;",
            oldText = "const/4 v0, 1",
            newText = "const/4 v0, 2"
        )
        val outcome = engine(apk).execute(req)
        assertTrue(outcome.message, outcome.ok)

        val out = outcome.outputApk!!
        val classes2 = SmaliTestFixtures.readEntry(out, "classes2.dex")
        assertFalse("目标 dex 应被修改", classes2.contentEquals(otherDex))
        val classes1 = SmaliTestFixtures.readEntry(out, "classes.dex")
        assertArrayEquals("非目标 dex 必须原样保留", barDex, classes1)
        assertEquals(listOf("classes2.dex"), outcome.changedFiles)
    }

    @Test fun invalidSmali_returnsAssembleFailed_andNoOutputApk() = runBlocking {
        val apk = buildSingleApk()
        val req = SmaliPatchRequest(
            action = "patch", apk = apk.absolutePath,
            className = "com.foo.Bar",
            oldText = "invoke-direct {p0}, Ljava/lang/Object;-><init>()V",
            newText = "this-is-not-valid"
        )
        val outcome = engine(apk).execute(req)
        assertFalse(outcome.ok)
        assertNull(outcome.outputApk)
        assertTrue(
            "实际=${outcome.errorCode}",
            outcome.errorCode == SmaliErrorCode.BAD_SMALI ||
                outcome.errorCode == SmaliErrorCode.ASSEMBLE_FAILED
        )
        // 最终产物目录没有遗留 apk
        val outDir = File(filesDir, "smali-patch").listFiles()
            ?.flatMap { it.listFiles()?.toList().orEmpty() }
            ?.firstOrNull()?.let { File(it, "out") }
        assertTrue(outDir == null || outDir.listFiles().isNullOrEmpty())
        // 原 APK 备份仍保留
        val backup = File(filesDir, "smali-patch").walkTopDown()
            .firstOrNull { it.name == "original.apk" }
        assertNotNull(backup)
    }

    @Test fun timeout_returnsTimeout() = runBlocking {
        val apk = buildSingleApk()
        val latch = CountDownLatch(1)
        val resolver = SmaliInputResolver { _, _ ->
            latch.countDown()
            Thread.sleep(5000)
            SmaliInputResolver.Resolved(apk, apk.name, false)
        }
        val keys = SmaliKeyProvider { SmaliSigningKey(keyPair.first, keyPair.second) }
        val eng = SmaliPatchEngine(
            filesDir = filesDir, inputResolver = resolver, keyProvider = keys,
            packageReader = SmaliPackageInfoReader { null }
        )
        val req = SmaliPatchRequest(
            action = "patch", apk = apk.absolutePath, timeoutMs = 800,
            className = "Lcom/foo/Bar;", oldText = "x", newText = "y"
        )
        val outcome = eng.execute(req)
        assertEquals(SmaliErrorCode.TIMEOUT, outcome.errorCode)
    }

    @Test fun cancel_returnsCancelled() = runBlocking {
        val apk = buildSingleApk()
        val entered = CountDownLatch(1)
        val resolver = SmaliInputResolver { _, _ ->
            entered.countDown()
            Thread.sleep(5000)
            SmaliInputResolver.Resolved(apk, apk.name, false)
        }
        val keys = SmaliKeyProvider { SmaliSigningKey(keyPair.first, keyPair.second) }
        val eng = SmaliPatchEngine(
            filesDir = filesDir, inputResolver = resolver, keyProvider = keys,
            packageReader = SmaliPackageInfoReader { null }
        )
        val req = SmaliPatchRequest(
            action = "patch", apk = apk.absolutePath,
            className = "Lcom/foo/Bar;", oldText = "x", newText = "y"
        )
        val deferred = async { eng.execute(req) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        deferred.cancel()
        // 引擎遵循协作式取消：父取消以 CancellationException 传播，由工具层映射 CANCELLED。
        val thrown = runCatching { deferred.await() }.exceptionOrNull()
        assertTrue("应传播 CancellationException，实际=$thrown", thrown is kotlinx.coroutines.CancellationException)
    }

    @Test fun packageInfoMissing_doesNotFailAndAddsWarning() = runBlocking {
        val apk = buildSingleApk()
        val req = SmaliPatchRequest(
            action = "patch", apk = apk.absolutePath,
            className = "Lcom/foo/Bar;", oldText = "const/4 v0, 1", newText = "nop\nconst/4 v0, 1"
        )
        val outcome = engine(apk, packageReader = SmaliPackageInfoReader { null }).execute(req)
        assertTrue(outcome.ok)
        assertNull(outcome.packageName)
        assertTrue(outcome.warnings.any { it.contains("packageName") })
    }

    private fun sha256(f: File): String =
        MessageDigest.getInstance("SHA-256").digest(f.readBytes())
            .joinToString("") { "%02x".format(it) }
}
