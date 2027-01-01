package com.aicode.feature.smali

import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.axml.AxmlPatchTool
import com.aicode.feature.smali.domain.AxmlPatchOutcome
import com.aicode.feature.smali.domain.AxmlPatchRequest
import com.aicode.feature.smali.domain.AxmlPatcher
import com.aicode.feature.smali.domain.axml.AxmlErrorCode
import com.aicode.feature.smali.domain.AxmlInspectResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AxmlPatchToolTest {

    private fun toolWith(patcher: AxmlPatcher) = AxmlPatchTool(patcher)

    private fun args(vararg pairs: Pair<String, Any?>): Map<String, JsonElement> =
        pairs.associate { (k, v) ->
            k to when (v) {
                is Int -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v?.toString())
            }
        }

    @Test fun missingAction_returnsBadArgs() = runBlocking {
        val t = toolWith { error("不应调用") }
        val result = t.execute(args("apk" to "x.apk"))
        assertEquals(AxmlErrorCode.BAD_ARGS, (result as ToolResult.Error).code)
    }

    @Test fun missingApk_returnsBadArgs() = runBlocking {
        val t = toolWith { error("不应调用") }
        val result = t.execute(args("action" to "inspect"))
        assertEquals(AxmlErrorCode.BAD_ARGS, (result as ToolResult.Error).code)
    }

    @Test fun emptyNewValue_isPreservedAsEmptyString() = runBlocking {
        var captured: AxmlPatchRequest? = null
        val t = toolWith { req ->
            captured = req
            AxmlPatchOutcome(action = "patch", success = true, message = "ok")
        }
        t.execute(
            args(
                "action" to "patch", "apk" to "x.apk",
                "nodePath" to "manifest/application", "attrName" to "label",
                "newValue" to ""
            )
        )
        assertEquals("", captured?.newValue)
    }

    @Test fun inspectSuccess_serializesNodesAndEntries() = runBlocking {
        val inspect = AxmlInspectResult(
            entry = "AndroidManifest.xml",
            entries = emptyList(),
            stringCount = 156,
            utf8 = false,
            totalNodes = 42,
            limit = 50,
            offset = 0,
            nodes = emptyList(),
            truncated = false
        )
        val t = toolWith {
            AxmlPatchOutcome(action = "inspect", success = true, inspect = inspect)
        }
        val result = t.execute(args("action" to "inspect", "apk" to "x.apk"))
        assertTrue(result is ToolResult.Success)
        val data = (result as ToolResult.Success).data
        assertEquals("true", data.jsonObject["success"]?.jsonPrimitive?.content)
        assertEquals(156, data.jsonObject["inspect"]?.jsonObject?.get("stringCount")?.jsonPrimitive?.content?.toInt())
    }

    @Test fun ambiguousError_carriesCodeAndMachineDetails() = runBlocking {
        val t = toolWith {
            AxmlPatchOutcome(
                action = "patch", success = false,
                code = AxmlErrorCode.AMBIGUOUS_MATCH,
                message = "匹配到多处",
                details = mapOf(
                    "oldValue" to "androidx.startup",
                    "candidates" to "[{\"nodePath\":\"manifest/application\"}]"
                )
            )
        }
        val result = t.execute(
            args("action" to "patch", "apk" to "x.apk", "oldValue" to "androidx.startup", "newValue" to "y")
        )
        assertTrue(result is ToolResult.Error)
        val err = result as ToolResult.Error
        assertEquals(AxmlErrorCode.AMBIGUOUS_MATCH, err.code)
        assertNotNull(err.details)
        assertEquals("androidx.startup", err.details!!["oldValue"]?.jsonPrimitive?.content)
        assertTrue(err.details!!["candidates"]?.jsonPrimitive?.content?.contains("nodePath") == true)
        // 失败不得带产物字段。
        assertNull(err.details!!["outputApk"])
    }

    @Test fun notSupportedError_carriesReason() = runBlocking {
        val t = toolWith {
            AxmlPatchOutcome(
                action = "patch", success = false,
                code = AxmlErrorCode.NOT_SUPPORTED,
                message = "非字符串类型",
                details = mapOf("reason" to "non_string_typed_value", "valueType" to "1")
            )
        }
        val result = t.execute(
            args("action" to "patch", "apk" to "x.apk", "stringIndex" to 3, "newValue" to "y")
        )
        val err = result as ToolResult.Error
        assertEquals(AxmlErrorCode.NOT_SUPPORTED, err.code)
        assertEquals("non_string_typed_value", err.details?.get("reason")?.jsonPrimitive?.content)
    }

    @Test fun cancellation_mapsToCancelled() = runBlocking {
        val t = toolWith { throw CancellationException("cancel") }
        val result = t.execute(args("action" to "inspect", "apk" to "x.apk"))
        assertEquals(AxmlErrorCode.CANCELLED, (result as ToolResult.Error).code)
    }
}
