package com.aicode.feature.vscreen.domain

import com.aicode.feature.vscreen.backend.BackendResult
import org.junit.Assert.assertEquals
import org.junit.Test

class VScreenResultMapperTest {

    @Test
    fun `known backend codes map to stable domain error codes`() {
        assertEquals(
            VScreenErrorCode.CAPABILITY_UNAVAILABLE,
            VScreenResultMapper.map(BackendResult.CODE_CAPABILITY_UNAVAILABLE)
        )
        assertEquals(
            VScreenErrorCode.SESSION_INACTIVE,
            VScreenResultMapper.map(BackendResult.CODE_SESSION_INACTIVE)
        )
        assertEquals(
            VScreenErrorCode.GENERATION_EXPIRED,
            VScreenResultMapper.map(BackendResult.CODE_GENERATION_EXPIRED)
        )
        assertEquals(
            VScreenErrorCode.LAUNCHED_ON_MAIN_DISPLAY,
            VScreenResultMapper.map(BackendResult.CODE_LAUNCHED_ON_MAIN_DISPLAY)
        )
        assertEquals(
            VScreenErrorCode.DISPLAY_REJECTED,
            VScreenResultMapper.map(BackendResult.CODE_DISPLAY_REJECTED)
        )
        assertEquals(
            VScreenErrorCode.BACKEND_UNAVAILABLE,
            VScreenResultMapper.map(BackendResult.CODE_UNAVAILABLE)
        )
    }

    @Test
    fun `unknown code falls back to unknown`() {
        assertEquals(VScreenErrorCode.UNKNOWN, VScreenResultMapper.map("SOMETHING_NEW"))
        assertEquals(VScreenErrorCode.UNKNOWN, VScreenResultMapper.map(null))
    }
}
