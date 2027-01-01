package com.aicode.feature.smali

import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.smali.domain.PackageSnapshot
import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliExporter
import com.aicode.feature.smali.domain.SmaliInputResolver
import com.aicode.feature.smali.domain.SmaliKeyProvider
import com.aicode.feature.smali.domain.SmaliPackageInfoReader
import com.aicode.feature.smali.domain.SmaliPatchEngine
import com.aicode.feature.smali.domain.SmaliPatchException
import com.aicode.feature.smali.domain.SmaliPatchOutcome
import com.aicode.feature.smali.domain.SmaliPatcher
import com.aicode.feature.smali.domain.SmaliSigningKey
import com.aicode.feature.agent.domain.tool.smali.ApkSmaliPatchTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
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

class ApkSmaliPatchToolTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var filesDir: File
    private val keyPair by lazy { com.aicode.feature.loghunter.data.SelfSignedCert.ensure(tmp.root) }

    @Before fun setUp() {
        filesDir = tmp.newFolder("files")
    }

    private fun tool(
        resolver: SmaliInputResolver,
        keys: SmaliKeyProvider = SmaliKeyProvider { SmaliSigningKey(keyPair.first, keyPair.second) },
        pkg: SmaliPackageInfoReader = SmaliPackageInfoReader {
            PackageSnapshot("com.example.app", "1.0")
        },
        exporter: SmaliExporter? = null
    ): ApkSmaliPatchTool {
        val engine = SmaliPatchEngine(
            filesDir = filesDir,
            inputResolver = resolver,
            keyProvider = keys,
            packageReader = pkg,
            exporter = exporter
        )
        return ApkSmaliPatchTool(engine)
    }

    private fun toolWith(patcher: SmaliPatcher) = ApkSmaliPatchTool(patcher)

    private fun args(vararg pairs: Pair<String, Any?>): Map<String, kotlinx.serialization.json.JsonElement> =
        pairs.associate { (k, v) ->
            k to when (v) {
                is Int -> kotlinx.serialization.json.JsonPrimitive(v)
                is Boolean -> kotlinx.serialization.json.JsonPrimitive(v)
                else -> kotlinx.serialization.json.JsonPrimitive(v?.toString())
            }
        }

    @Test fun missingAction_returnsBadArgs() = runBlocking {
        val t = tool(SmaliInputResolver { _, _ -> error("不应调用") })
        val result = t.execute(args("apk" to "x.apk"))
        assertTrue(result is ToolResult.Error)
        assertEquals(SmaliErrorCode.BAD_ARGS, (result as ToolResult.Error).code)
    }

    @Test fun missingApk_returnsBadArgs() = runBlocking {
        val t = tool(SmaliInputResolver { _, _ -> error("不应调用") })
        val result = t.execute(args("action" to "inspect"))
        assertEquals(SmaliErrorCode.BAD_ARGS, (result as ToolResult.Error).code)
    }

    @Test fun classNameAndSmaliPathBoth_returnsBadArgs() = runBlocking {
        val t = tool(SmaliInputResolver { _, _ -> error("不应调用") })
        val result = t.execute(
            args("action" to "inspect", "apk" to "x", "className" to "A", "smaliPath" to "a.smali")
        )
        assertEquals(SmaliErrorCode.BAD_ARGS, (result as ToolResult.Error).code)
    }

    @Test fun permissionDenied_fromResolver_passthrough() = runBlocking {
        val resolver = SmaliInputResolver { _, _ ->
            throw SmaliPatchException(SmaliErrorCode.PERMISSION_DENIED, "无权读取")
        }
        val t = tool(resolver)
        val result = t.execute(args("action" to "inspect", "apk" to "content://x", "className" to "A"))
        assertTrue(result is ToolResult.Error)
        assertEquals(SmaliErrorCode.PERMISSION_DENIED, (result as ToolResult.Error).code)
    }

    @Test fun noMatch_errorCodePassthrough() = runBlocking {
        val apk = File(tmp.root, "base.apk")
        val dex = SmaliTestFixtures.assembleDex(
            SmaliTestFixtures.BAR_SMALI, File(tmp.root, "classes.dex")
        )
        SmaliTestFixtures.buildApk(apk, mapOf("classes.dex" to dex.readBytes()))
        val resolver = SmaliInputResolver { _, _ ->
            SmaliInputResolver.Resolved(apk, "base.apk", false)
        }
        val t = tool(resolver)
        val result = t.execute(
            args(
                "action" to "patch", "apk" to apk.absolutePath,
                "className" to "Lcom/foo/Bar;",
                "oldText" to "this-text-does-not-exist-xyz",
                "newText" to "nop"
            )
        )
        assertTrue(result is ToolResult.Error)
        val err = result as ToolResult.Error
        assertEquals(SmaliErrorCode.NO_MATCH, err.code)
        assertTrue(err.message.contains("0 次") || err.message.contains("没有精确匹配"))
    }

    @Test fun success_returnsStableJsonContract() = runBlocking {
        val apk = File(tmp.root, "base.apk")
        val dex = SmaliTestFixtures.assembleDex(
            SmaliTestFixtures.BAR_SMALI, File(tmp.root, "classes.dex")
        )
        SmaliTestFixtures.buildApk(apk, mapOf("classes.dex" to dex.readBytes()))
        // oldText 与 baksmali 字面量渲染解耦：取实际反汇编出的 const 行并改立即数。
        val constLine = SmaliTestFixtures.firstInstructionLine(
            SmaliTestFixtures.disassembledClassText(dex, "Lcom/foo/Bar;"), "const/4"
        )
        val resolver = SmaliInputResolver { _, _ ->
            SmaliInputResolver.Resolved(apk, "base.apk", false)
        }
        val t = tool(resolver)
        val result = t.execute(
            args(
                "action" to "patch", "apk" to apk.absolutePath,
                "className" to "com.foo.Bar",
                "oldText" to constLine,
                "newText" to SmaliTestFixtures.replaceImmediate(constLine, "2")
            )
        )
        assertTrue("${result::class.simpleName}: $result", result is ToolResult.Success)
        val json = (result as ToolResult.Success).data as JsonObject
        assertEquals(true, json["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("success", json["status"]!!.jsonPrimitive.content)
        assertEquals("patch", json["action"]!!.jsonPrimitive.content)
        assertFalse(json["outputApk"]!!.jsonPrimitive.content.isBlank())
        assertNotNull(json["sha256"]!!.jsonPrimitive.content)
        assertEquals("com.example.app", json["packageName"]!!.jsonPrimitive.content)
        assertEquals("1.0", json["versionName"]!!.jsonPrimitive.content)
        val changed = (json["changedFiles"] as kotlinx.serialization.json.JsonArray)
        assertEquals(1, changed.size)
        assertEquals("classes.dex", changed[0].jsonPrimitive.content)
        assertTrue(json.containsKey("warnings"))
        assertTrue(json.containsKey("errorCode"))
        assertTrue(json.containsKey("data"))
        // 失败时不得伪造 outputApk：这里是成功路径，确认文件真实存在
        val path = json["outputApk"]!!.jsonPrimitive.content
        assertTrue(File(path).exists())
    }

    @Test fun inspect_returnsPagedMethods() = runBlocking {
        val apk = File(tmp.root, "base.apk")
        val dex = SmaliTestFixtures.assembleDex(
            SmaliTestFixtures.BAR_SMALI, File(tmp.root, "classes.dex")
        )
        SmaliTestFixtures.buildApk(apk, mapOf("classes.dex" to dex.readBytes()))
        val resolver = SmaliInputResolver { _, _ ->
            SmaliInputResolver.Resolved(apk, "base.apk", false)
        }
        val t = tool(resolver)
        val result = t.execute(
            args("action" to "inspect", "apk" to apk.absolutePath, "smaliPath" to "com/foo/Bar.smali",
                "limit" to 10, "offset" to 0)
        )
        assertTrue(result is ToolResult.Success)
        val json = (result as ToolResult.Success).data as JsonObject
        val data = json["data"] as JsonObject
        assertEquals("Lcom/foo/Bar;", data["className"]!!.jsonPrimitive.content)
        assertTrue(data["total"]!!.jsonPrimitive.content.toInt() >= 1)
        val methods = data["methods"].toString()
        assertTrue(methods.contains("onButtonClick"))
    }

    @Test fun toolNameAndCapabilities() {
        val t = tool(SmaliInputResolver { _, _ -> error("unused") })
        assertEquals("apk_smali_patch", t.name)
        assertTrue(t.metadata.summary.isNotBlank())
        assertTrue(t.description.isNotBlank())
        assertTrue(t.parameters.containsKey("action"))
        assertTrue(t.parameters.containsKey("methodSignature"))
        assertTrue(t.parameters.containsKey("timeoutMs"))
        // patch 默认能力包含写与 APK 修改
        assertTrue(t.capabilities.any { it.name == "MODIFY_APK" })
        assertEquals(
            setOf(com.aicode.feature.agent.domain.tool.ToolCapability.READ_WORKSPACE),
            t.effectiveCapabilities(args("action" to "inspect"))
        )
        assertEquals(
            setOf(
                com.aicode.feature.agent.domain.tool.ToolCapability.WRITE_WORKSPACE,
                com.aicode.feature.agent.domain.tool.ToolCapability.MODIFY_APK
            ),
            t.effectiveCapabilities(args("action" to "patch"))
        )
    }

    @Test fun cancelledOutcome_mapsToErrorAndNoSuccess() = runBlocking {
        val patcher = SmaliPatcher {
            SmaliPatchOutcome.cancelled("patch", timeout = false)
        }
        val result = toolWith(patcher).execute(
            args("action" to "patch", "apk" to "x.apk", "className" to "A",
                "oldText" to "a", "newText" to "b")
        )
        assertTrue(result is ToolResult.Error)
        assertEquals(SmaliErrorCode.CANCELLED, (result as ToolResult.Error).code)
    }

    @Test fun timeoutOutcome_mapsToError() = runBlocking {
        val patcher = SmaliPatcher {
            SmaliPatchOutcome.cancelled("patch", timeout = true)
        }
        val result = toolWith(patcher).execute(
            args("action" to "patch", "apk" to "x.apk", "className" to "A",
                "oldText" to "a", "newText" to "b")
        )
        assertEquals(SmaliErrorCode.TIMEOUT, (result as ToolResult.Error).code)
    }

    @Test fun permissionDeniedFromPatcher_passthrough() = runBlocking {
        val patcher = SmaliPatcher {
            throw SmaliPatchException(SmaliErrorCode.PERMISSION_DENIED, "无权读取")
        }
        val result = toolWith(patcher).execute(
            args("action" to "inspect", "apk" to "content://x", "className" to "A")
        )
        assertEquals(SmaliErrorCode.PERMISSION_DENIED, (result as ToolResult.Error).code)
    }
}
