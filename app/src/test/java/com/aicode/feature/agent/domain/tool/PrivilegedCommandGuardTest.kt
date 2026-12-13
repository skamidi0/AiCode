package com.aicode.feature.agent.domain.tool

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PrivilegedCommandGuardTest {

    @Test
    fun packageNameRejectsBlankAndIllegalCharacters() {
        assertThrows(IllegalArgumentException::class.java) {
            PrivilegedCommandGuard.requirePackage(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivilegedCommandGuard.requirePackage("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivilegedCommandGuard.requirePackage("com/example app")
        }
        assertEquals("com.example.app", PrivilegedCommandGuard.requirePackage("com.example.app"))
    }

    @Test
    fun timeoutIsClampedToSupportedRange() {
        val empty = emptyMap<String, JsonElement>()
        assertEquals(10_000L, PrivilegedCommandGuard.resolveTimeoutMs(empty))

        val tooShort = mapOf("timeout" to JsonPrimitive(0))
        assertEquals(1_000L, PrivilegedCommandGuard.resolveTimeoutMs(tooShort))

        val tooLong = mapOf("timeout" to JsonPrimitive(300))
        assertEquals(180_000L, PrivilegedCommandGuard.resolveTimeoutMs(tooLong))
    }

    @Test
    fun errorCodeMapsValidationFailureToBadArgs() {
        assertEquals("BAD_ARGS", PrivilegedCommandGuard.errorCode(IllegalArgumentException("bad")))
        assertEquals("INTERNAL", PrivilegedCommandGuard.errorCode(RuntimeException("boom")))
    }
}
