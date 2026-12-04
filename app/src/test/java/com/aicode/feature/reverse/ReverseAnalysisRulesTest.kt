package com.aicode.feature.reverse

import com.aicode.feature.reverse.analysis.EndpointExtractor
import com.aicode.feature.reverse.analysis.ReferenceExtractor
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
        assertTrue(rules.any { it.id == "ALLOW_BACKUP" })
    }

    @Test
    fun extractsRootBaseUrlFromEndpointUrl() {
        val strings = listOf("https://api.example.com:8443/v1/users")

        val bases = EndpointExtractor.extractBaseUrls(strings)

        assertTrue(bases.any { it.kind == "BASE_URL" && it.value == "https://api.example.com:8443" })
    }

    @Test
    fun stringRuleFlagsCertificateValidationHint() {
        val rules = SecurityRules.scanStrings(listOf("javax/net/ssl/TrustManager"))

        assertTrue(rules.any { it.id == "TRUST_MANAGER" })
    }

    @Test
    fun extractClassMethodAndFieldReferenceCandidates() {
        val strings = listOf(
            "Lcom/example/Repository;",
            "Lcom/example/Api;->login(Ljava/lang/String;)Lokhttp3/Response;",
            "Lcom/example/Model;->name:Ljava/lang/String;"
        )

        val references = ReferenceExtractor.extract(strings)

        assertTrue(references.any { it.kind == "CLASS" && it.owner == "com/example/Repository" })
        assertTrue(references.any { it.kind == "METHOD" && it.owner == "com/example/Api" && it.member == "login" })
        assertTrue(references.any { it.kind == "FIELD" && it.owner == "com/example/Model" && it.member == "name" })
    }
}
