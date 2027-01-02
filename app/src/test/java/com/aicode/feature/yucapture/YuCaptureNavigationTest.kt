package com.aicode.feature.yucapture

import com.aicode.feature.settings.presentation.component.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Test

class YuCaptureNavigationTest {
    @Test
    fun drawerKeyMapsToYuCaptureSection() {
        assertEquals(SettingsSection.YuCapture, SettingsSection.fromKey("yucapture"))
    }
}
