package com.aicode.feature.smali

import com.aicode.feature.loghunter.data.SelfSignedCert
import com.aicode.feature.smali.domain.AxmlPatchEngine
import com.aicode.feature.smali.domain.AxmlPatchRequest
import com.aicode.feature.smali.domain.PackageSnapshot
import com.aicode.feature.smali.domain.SmaliExporter
import com.aicode.feature.smali.domain.SmaliInputResolver
import com.aicode.feature.smali.domain.SmaliKeyProvider
import com.aicode.feature.smali.domain.SmaliPackageInfoReader
import com.aicode.feature.smali.domain.SmaliSigningKey
import com.aicode.feature.smali.domain.AlignedApkPacker
import com.aicode.feature.smali.domain.SmaliApkSigner
import com.aicode.feature.smali.domain.ZipAlignmentInspector
import com.aicode.feature.smali.domain.axml.AxmlDocument
import com.aicode.feature.smali.domain.axml.AxmlErrorCode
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
import org.junit.rules.Timeout
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

class AxmlPatchEngineTest {

    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val globalTimeout = Timeout.builder()
        .withTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
        .withLookingForStuckThread(true).build()

    private lateinit var filesDir: File
    private val keyPair by lazy { SelfSignedCert.ensure(tmp.root) }
    private val manifestBytes: ByteArray by lazy {
        javaClass.getResourceAsStream("/smali/AndroidManifest.xml")!!.use { it.readBytes() }
    }

    @Before fun setUp() { filesDir = tmp.newFolder("files") }

    private fun engine(
        exporter: SmaliExporter? = null,
        resolverBlock: ((String, File) -> SmaliInputResolver.Resolved)? = null
    ): AxmlPatchEngine {
        val resolver = SmaliInputResolver { ref, scratch ->
            resolverBlock?.invoke(ref, scratch)
                ?: SmaliInputResolver.Resolved(File(ref), File(ref).name, false)
        }
        return AxmlPatchEngine(
            filesDir = filesDir,
            inputResolver = resolver,
            keyProvider = SmaliKeyProvider { SmaliSigningKey(keyPair.first, keyPair.second) },
            packageReader = SmaliPackageInfoReader { PackageSnapshot("com.skimd.debug", "1.0") },
            exporter = exporter
        )
    }

    private fun buildApk(
        name: String = "base.apk",
        manifest: ByteArray = manifestBytes,
        extra: Map<String, ByteArray> = emptyMap(),
        stored: Set<String> = emptySet(),
        includeOldSignature: Boolean = true
    ): File {
        val apk = File(tmp.root, name)
        SmaliTestFixtures.buildApk(
            apk,
            dexEntries = emptyMap(),
            androidManifest = manifest,
            includeOldSignature = includeOldSignature,
            extraEntries = extra,
            storedEntries = stored
        )
        return apk
    }

    private fun uniqueEditableValue(): Pair<String, String> {
        val doc = AxmlDocument.parse("AndroidManifest.xml", manifestBytes)
        val grouped = doc.slots.filter { it.value.isNotEmpty() }.groupBy { it.value }
        val (value, slots) = grouped.entries.first { it.value.size == 1 }
        return value to slots.first().stringIndex.toString()
    }

    @Test fun patch_rewritesOnlyManifest_otherEntriesBytesAndOrderPreserved_signedAlignedExported() =
        runBlocking {
            val blob = ByteArray(2048) { (it * 7 + 3).toByte() }
            val resXml = manifestBytes // 作为 res/xml 条目（结构合法的 AXML 字节）
            val apk = buildApk(
                extra = mapOf(
                    "res/raw/blob.bin" to blob,
                    "res/xml/shortcuts.xml" to resXml,
                    "assets/data.txt" to "hello-assets".toByteArray()
                ),
                stored = setOf("res/raw/blob.bin")
            )
            val (oldValue, _) = uniqueEditableValue()
            val newVal = "$oldValue-axml2"

            val exportDir = tmp.newFolder("export")
            val exporter = SmaliExporter { input, displayName ->
                val target = File(exportDir, displayName)
                input.copyTo(target, overwrite = true)
                SmaliExporter.Exported(target.absolutePath, "content://export/$displayName")
            }
            val outcome = engine(exporter).execute(
                AxmlPatchRequest(
                    action = "patch", apkPath = apk.absolutePath,
                    oldValue = oldValue, newValue = newVal
                )
            )

            assertTrue("message=${outcome.message}", outcome.success)
            assertNotNull(outcome.outputApk)
            val out = File(outcome.outputApk!!)
            assertTrue(out.exists())
            assertEquals("content://export/${out.name}", outcome.outputUri)
            assertEquals(sha256(out), outcome.sha256)
            assertEquals("AndroidManifest.xml", outcome.entry)

            // 1) 目标条目已更新且可再次解析。
            val patchedManifest = SmaliTestFixtures.readEntry(out, "AndroidManifest.xml")
            val reparsed = AxmlDocument.parse("AndroidManifest.xml", patchedManifest)
            assertTrue(reparsed.pool.strings.any { it == newVal })

            // 2) 应用载荷条目（排除由 apksig 重写/重排的 v1 签名元数据：MANIFEST.MF 与
            //    .SF/.RSA 等）解压后字节完全一致、相对顺序保持。重打包阶段的严格保序由
            //    packer_removesOldSignatures... 用例覆盖；apksig 签名时会把 MANIFEST.MF
            //    放到 ZIP 末尾并新增签名文件，这是标准行为，不参与载荷顺序比较。
            val originalNames = SmaliTestFixtures.entryNames(apk)
            val outputNames = SmaliTestFixtures.entryNames(out)
            val expectedRetained = originalNames.filter { !isV1SignatureMetadata(it) }
            val outputNonSignature = outputNames.filter { !isV1SignatureMetadata(it) }
            assertEquals("应用载荷条目顺序必须一致", expectedRetained, outputNonSignature)
            assertTrue(
                "签名后必须存在 META-INF/MANIFEST.MF",
                outputNames.any { it.equals("META-INF/MANIFEST.MF", ignoreCase = true) }
            )
            listOf("res/raw/blob.bin", "res/xml/shortcuts.xml", "assets/data.txt").forEach { n ->
                assertArrayEquals(
                    "非目标条目 $n 字节必须保持",
                    SmaliTestFixtures.readEntry(apk, n),
                    SmaliTestFixtures.readEntry(out, n)
                )
            }

            // 3) 旧签名删除与 MANIFEST 逐条目摘要裁剪发生在“未签名重打包”阶段，
            //    由 packer 直接测试覆盖（见 packer_removesOldSignaturesAndStripsManifest）；
            //    最终产物的 MANIFEST.MF/签名由 apksig 重新生成，不能在签名后断言旧摘要缺失。

            // 4) STORED 条目 4 字节对齐。
            val misaligned = ZipAlignmentInspector.inspect(out)
                .filter { it.method == java.util.zip.ZipEntry.STORED && !it.aligned4 }
                .map { it.name }
            assertTrue("未对齐: $misaligned", misaligned.isEmpty())

            // 5) 签名校验。真实 manifest 的 minSdk>=24，apksig 默认按目标 SDK 只核验/报告
            //    v2（v1 签名块仍会生成）。因此：默认校验必须 verified+v2；v1 以签名元数据
            //    存在 + 强制低平台核验来证明其有效，而不是要求高 minSdk 下默认报告 v1。
            val verify = SmaliApkSigner.verify(out)
            assertTrue("errors=${verify.errors}", verify.verified)
            assertTrue("v2=${verify.v2} errors=${verify.errors}", verify.v2)
            val signedNames = SmaliTestFixtures.entryNames(out)
            assertTrue(
                "必须生成 v1 JAR 签名 .SF",
                signedNames.any { it.uppercase().endsWith(".SF") }
            )
            assertTrue(
                "必须生成 v1 JAR 签名块 .RSA/.DSA/.EC",
                signedNames.any { n ->
                    val u = n.uppercase()
                    u.endsWith(".RSA") || u.endsWith(".DSA") || u.endsWith(".EC")
                }
            )
            val lowSdkVerify = com.android.apksig.ApkVerifier.Builder(out)
                .setMinCheckedPlatformVersion(21)
                .build()
                .verify()
            assertTrue("低版本核验 errors=${lowSdkVerify.errors}", lowSdkVerify.isVerified)
            assertTrue("强制低平台(API21)下 v1 必须有效", lowSdkVerify.isVerifiedUsingV1Scheme)

            // 6) 备份保留。
            val backup = File(filesDir, "axml-patch").walkTopDown()
                .firstOrNull { it.name == "original.apk" }
            assertNotNull(backup)
        }

    @Test fun patch_resXmlEntry_isSupported_andRootManifestUntouched() = runBlocking {
        val apk = buildApk(extra = mapOf("res/xml/shortcuts.xml" to manifestBytes))
        val newVal = "res-xml-修改-值"
        // 直接用 res/xml 内一个唯一字符串（与根 manifest 同内容，取 package 值）。
        val outcome = engine().execute(
            AxmlPatchRequest(
                action = "patch", apkPath = apk.absolutePath,
                entry = "res/xml/shortcuts.xml",
                oldValue = "com.skimd.debug", newValue = newVal
            )
        )
        assertTrue(outcome.message, outcome.success)
        val out = File(outcome.outputApk!!)
        val changed = AxmlDocument.parse(
            "res/xml/shortcuts.xml",
            SmaliTestFixtures.readEntry(out, "res/xml/shortcuts.xml")
        )
        assertTrue(changed.pool.strings.any { it == newVal })
        // 根 AndroidManifest.xml 未被修改（仍是原始字节）。
        assertArrayEquals(manifestBytes, SmaliTestFixtures.readEntry(out, "AndroidManifest.xml"))
    }

    @Test fun pathEscape_entryRejected_noOutputApk() = runBlocking {
        val apk = buildApk()
        val outcome = engine().execute(
            AxmlPatchRequest(
                action = "patch", apkPath = apk.absolutePath,
                entry = "../escape.xml", oldValue = "a", newValue = "b"
            )
        )
        assertFalse(outcome.success)
        assertEquals(AxmlErrorCode.PATH_ESCAPE, outcome.code)
        assertNull(outcome.outputApk)
        assertNull(outcome.outputUri)
        assertNull(outcome.sha256)
    }

    @Test fun absoluteOrBackslashEntry_rejected() = runBlocking {
        val apk = buildApk()
        listOf("/AndroidManifest.xml", "res\\..\\x.xml", "C:\\x.xml").forEach { bad ->
            val outcome = engine().execute(
                AxmlPatchRequest(
                    action = "patch", apkPath = apk.absolutePath,
                    entry = bad, oldValue = "a", newValue = "b"
                )
            )
            assertEquals("entry=$bad", AxmlErrorCode.PATH_ESCAPE, outcome.code)
            assertNull(outcome.outputApk)
        }
    }

    @Test fun missingEntry_returnsAxmlEntryNotFound() = runBlocking {
        val apk = buildApk()
        val outcome = engine().execute(
            AxmlPatchRequest(
                action = "inspect", apkPath = apk.absolutePath,
                entry = "res/xml/none.xml"
            )
        )
        assertFalse(outcome.success)
        assertEquals(AxmlErrorCode.AXML_ENTRY_NOT_FOUND, outcome.code)
    }

    @Test fun resourcesArsc_rejected_withMachineReason() = runBlocking {
        val apk = buildApk(extra = mapOf("resources.arsc" to ByteArray(64) { 1 }))
        val outcome = engine().execute(
            AxmlPatchRequest(
                action = "patch", apkPath = apk.absolutePath,
                entry = "resources.arsc", oldValue = "a", newValue = "b"
            )
        )
        assertEquals(AxmlErrorCode.NOT_SUPPORTED, outcome.code)
        assertEquals("resources_arsc", outcome.details["reason"])
        assertNull(outcome.outputApk)
    }

    @Test fun nonBinaryManifest_rejected_noOutput() = runBlocking {
        val text = "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"/>".toByteArray()
        val apk = buildApk(manifest = text)
        val outcome = engine().execute(
            AxmlPatchRequest(
                action = "patch", apkPath = apk.absolutePath,
                oldValue = "x", newValue = "y"
            )
        )
        assertEquals(AxmlErrorCode.AXML_NOT_BINARY, outcome.code)
        assertNull(outcome.outputApk)
    }

    @Test fun corruptManifest_rejected_noOutput() = runBlocking {
        val apk = buildApk(manifest = manifestBytes.copyOf(40))
        val outcome = engine().execute(
            AxmlPatchRequest(
                action = "patch", apkPath = apk.absolutePath,
                oldValue = "x", newValue = "y"
            )
        )
        assertEquals(AxmlErrorCode.AXML_CORRUPT, outcome.code)
        assertNull(outcome.outputApk)
    }

    @Test fun timeout_returnsTimeout() = runBlocking {
        val apk = buildApk()
        val outcome = engine(resolverBlock = { _, _ ->
            Thread.sleep(5000)
            SmaliInputResolver.Resolved(apk, apk.name, false)
        }).execute(
            AxmlPatchRequest(
                action = "inspect", apkPath = apk.absolutePath, timeoutMs = 500
            )
        )
        assertEquals(AxmlErrorCode.TIMEOUT, outcome.code)
    }

    @Test fun inspect_listsEntriesAndNodes() = runBlocking {
        val apk = buildApk(extra = mapOf("res/xml/shortcuts.xml" to manifestBytes))
        val outcome = engine().execute(
            AxmlPatchRequest(action = "inspect", apkPath = apk.absolutePath)
        )
        assertTrue(outcome.success)
        val inspect = outcome.inspect!!
        assertTrue(inspect.entries.any { it.name == "AndroidManifest.xml" && it.binary })
        assertTrue(inspect.entries.any { it.name == "res/xml/shortcuts.xml" })
        assertTrue(inspect.totalNodes > 10)
        // 分页默认 50。
        assertEquals(50, inspect.limit)
        assertTrue(inspect.nodes.isNotEmpty())
        val manifest = inspect.nodes.first { it.tag == "manifest" }
        assertNotNull(manifest.path)
        assertTrue(manifest.attributes.any { it.name == "package" && it.editable })
    }

    @Test fun packer_removesOldSignaturesStripsManifestAndAlignsStored() {
        val blob = ByteArray(1024) { (it * 13 + 1).toByte() }
        val apk = buildApk(
            extra = mapOf("res/raw/blob.bin" to blob),
            stored = setOf("res/raw/blob.bin")
        )
        val unsigned = File(tmp.root, "unsigned.apk")
        val result = AlignedApkPacker.pack(
            apk, unsigned, mapOf("AndroidManifest.xml" to manifestBytes)
        )

        // 旧 v1 签名条目被删除。
        assertTrue(result.removedSignatureEntries.containsAll(listOf("META-INF/CERT.SF", "META-INF/CERT.RSA")))
        val originalNames = SmaliTestFixtures.entryNames(apk)
        val names = SmaliTestFixtures.entryNames(unsigned)
        assertFalse(names.any { isSignature(it) })
        assertEquals(listOf("AndroidManifest.xml"), result.changedEntries)

        // 未签名重打包阶段：除被删除的旧签名条目外，原始条目相对顺序严格保持（MANIFEST.MF 原位裁剪）。
        val expectedPackOrder = originalNames.filter { !isSignature(it) }
        assertEquals("pack 阶段必须严格保序", expectedPackOrder, names)

        // 除目标 AXML 与有意裁剪的 MANIFEST.MF 外，其余所有条目解压字节必须与原包一致。
        originalNames
            .filter { n ->
                !isSignature(n) &&
                    !n.equals("META-INF/MANIFEST.MF", ignoreCase = true) &&
                    n != "AndroidManifest.xml"
            }
            .forEach { n ->
                assertArrayEquals(
                    "非目标条目 $n 字节必须保持",
                    SmaliTestFixtures.readEntry(apk, n),
                    SmaliTestFixtures.readEntry(unsigned, n)
                )
            }
        assertArrayEquals(blob, SmaliTestFixtures.readEntry(unsigned, "res/raw/blob.bin"))

        // STORED 条目 4 字节对齐（签名前阶段）。
        val misaligned = ZipAlignmentInspector.inspect(unsigned)
            .filter { it.method == java.util.zip.ZipEntry.STORED && !it.aligned4 }
            .map { it.name }
        assertTrue("未对齐: $misaligned", misaligned.isEmpty())

        // 含逐条目摘要的 MANIFEST.MF 被裁剪为仅主属性段（模拟真实签名前的清单）。
        val fullManifest =
            "Manifest-Version: 1.0\r\nCreated-By: test\r\n\r\n" +
                "Name: AndroidManifest.xml\r\nSHA-256-Digest: abcdef\r\n\r\n"
        val stripped = String(
            AlignedApkPacker.stripManifest(fullManifest.toByteArray(Charsets.UTF_8)),
            Charsets.UTF_8
        )
        assertFalse(stripped.contains("Name: AndroidManifest.xml"))
        assertTrue(stripped.startsWith("Manifest-Version: 1.0"))
    }

    private fun isSignature(name: String): Boolean {
        if (!name.startsWith("META-INF/", ignoreCase = true)) return false
        val rest = name.substring("META-INF/".length)
        if (rest.isEmpty() || rest.contains('/')) return false
        val u = rest.uppercase()
        return u.endsWith(".SF") || u.endsWith(".RSA") || u.endsWith(".DSA") || u.endsWith(".EC")
    }

    /** 签名完成后由 apksig 重写/可能重排的 v1 元数据（MANIFEST.MF + 签名块）。 */
    private fun isV1SignatureMetadata(name: String): Boolean =
        isSignature(name) || name.equals("META-INF/MANIFEST.MF", ignoreCase = true)

    private fun sha256(f: File): String =
        MessageDigest.getInstance("SHA-256").digest(f.readBytes())
            .joinToString("") { "%02x".format(it) }
}
