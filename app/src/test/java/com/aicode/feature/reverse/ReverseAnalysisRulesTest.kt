package com.aicode.feature.reverse

import com.aicode.feature.reverse.analysis.EndpointExtractor
import com.aicode.feature.reverse.analysis.SecurityRules
import com.aicode.feature.reverse.triage.ComponentSummary
import com.aicode.feature.reverse.triage.ManifestSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReverseAnalysisRulesTest {

    @Test
    fun extractsUrlPathAndBearerSecret() {
        val strings = listOf(
            "GET https://api.example.com/v1/login Authorization: Bearer abc1234567890",
            "okhttp3/InternalInterceptor"
        )

        val endpoints = EndpointExtractor.extractUrls(strings)
        val secrets = EndpointExtractor.extractSecrets(strings)

        assertTrue(endpoints.any { it.value.contains("api.example.com/v1/login") })
        assertTrue(secrets.any { it.label == "Bearer" })
    }

    @Test
    fun manifestRuleFlagsExportedActivity() {
        val manifest = ManifestSummary(
            packageName = "com.example.app",
            versionName = "1.0",
            versionCode = 1,
            minSdk = 26,
            targetSdk = 34,
            applicationClass = "com.example.App",
            permissions = emptyList(),
            activities = listOf(ComponentSummary("com.example.Exported", exported = true, permission = null)),
            services = emptyList(),
            receivers = emptyList(),
            providers = emptyList(),
            debuggable = false,
            allowBackup = true,
            cleartextTraffic = false,
            launcherActivity = "com.example.Main",
            source = "archive",
            error = null
        )

        val rules = SecurityRules.scanManifest(manifest)

        assertEquals("EXPORTED_ACTIVITY", rules.first().id)
    }

    @Test
    fun stringRuleFlagsCertificateValidationHint() {
        val rules = SecurityRules.scanStrings(listOf("javax/net/ssl/TrustManager"))

        assertTrue(rules.any { it.id == "TRUST_MANAGER" })
    }
}
