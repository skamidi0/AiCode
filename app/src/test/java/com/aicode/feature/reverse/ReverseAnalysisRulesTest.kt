package com.aicode.feature.reverse

import com.aicode.feature.reverse.analysis.DexClassMethod
import com.aicode.feature.reverse.analysis.DexClassModelExtractor
import com.aicode.feature.reverse.analysis.EndpointExtractor
import com.aicode.feature.reverse.analysis.NetworkStackClueExtractor
import com.aicode.feature.reverse.analysis.ReferenceExtractor
import com.aicode.feature.reverse.analysis.RelationExtractor
import com.aicode.feature.reverse.analysis.SecurityRules
import com.aicode.feature.reverse.triage.ApkArchiveResolver
import com.aicode.feature.reverse.triage.ApkFingerprint
import com.aicode.feature.reverse.triage.ComponentSummary
import com.aicode.feature.reverse.triage.ManifestSummary
import com.aicode.feature.reverse.triage.ResolvedApk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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

    @Test
    fun relationGraphKeepsOwnerTargetMemberEdges() {
        val strings = listOf(
            "Lcom/example/Api;->login(Ljava/lang/String;)Lokhttp3/Response;",
            "Lcom/example/Model;->name:Ljava/lang/String;"
        )

        val graph = RelationExtractor.extract(strings)

        assertTrue(graph.nodes.any { it.className == "com/example/Api" })
        assertTrue(graph.nodes.any { it.className == "okhttp3/Response" })
        assertTrue(graph.edges.any {
            it.kind == "METHOD_REF" && it.owner == "com/example/Api" &&
                it.target == "okhttp3/Response" && it.member == "login"
        })
        assertTrue(graph.edges.any {
            it.kind == "FIELD_REF" && it.owner == "com/example/Model" &&
                it.target == "java/lang/String" && it.member == "name"
        })
    }

    @Test
    fun extractsAuthorizationHeaderCandidate() {
        val strings = listOf("Authorization: Bearer abc1234567890")

        val secrets = EndpointExtractor.extractSecrets(strings)

        assertTrue(secrets.any { it.label == "Authorization" && it.value == "Bearer abc1234567890" })
    }

    @Test
    fun dynamicClassLoaderStringIsReportedAsLoadingClue() {
        val rules = SecurityRules.scanStrings(listOf("dalvik/system/DexClassLoader"))

        assertTrue(rules.any { it.id == "DYNAMIC_LOAD" })
    }

    @Test
    fun resolverExtractsApksFromBundleArchive() {
        val root = File.createTempFile("reverse-resolver", "")
        root.delete()
        root.mkdirs()
        val bundle = File(root, "sample.apks")
        ZipOutputStream(FileOutputStream(bundle)).use { zip ->
            listOf("base.apk", "split_config.arm64_v8a.apk").forEach { name ->
                zip.putNextEntry(ZipEntry(name))
                zip.write("apk".toByteArray())
                zip.closeEntry()
            }
        }

        val resolved = ApkArchiveResolver.resolve(bundle, File(root, "work"))

        assertEquals(2, resolved.size)
        assertTrue(resolved.all { it.source == "bundle" })
        assertTrue(resolved.any { it.file.name == "base.apk" })
    }

    @Test
    fun fingerprintHandlesEmptyApkWithoutCrash() {
        val file = File.createTempFile("empty-reverse", ".apk")
        file.writeBytes(ByteArray(0))

        val result = ApkFingerprint.analyze(listOf(ResolvedApk(file, "single-apk", file.name))).fingerprint

        assertEquals(0, result.dexCount)
        assertEquals("Unknown", result.framework)
    }

    @Test
    fun dexClassModelHandlesInvalidBytesWithoutCrash() {
        val empty = DexClassModelExtractor.parse(ByteArray(0))
        val garbage = DexClassModelExtractor.parse(ByteArray(112) { it.toByte() })

        assertTrue(empty.entries.isEmpty())
        assertTrue(garbage.entries.isEmpty())
        assertEquals(0, DexClassModelExtractor.extract(emptyList()).dexFileCount)
    }

    @Test
    fun networkStackCluesAreStaticEvidenceOnly() {
        val clues = NetworkStackClueExtractor.extract(
            listOf("retrofit2/Retrofit", "okhttp3/Interceptor", "io/ktor/client/HttpClient")
        )

        assertTrue(clues.any { it.framework == "Retrofit" })
        assertTrue(clues.any { it.framework == "OkHttp" })
        assertTrue(clues.any { it.framework == "Ktor" })
    }

    @Test
    fun kotlinNameMappingIsConservativeSuffixClue() {
        val mapping = DexClassModelExtractor.mappingFor("Lcom/example/OrderRepository;")

        requireNotNull(mapping)
        assertEquals("Repository", mapping.likelyKind)
        assertEquals("class-name-suffix-heuristic", mapping.source)
    }

    @Test
    fun nativeMethodPrototypeMarksNativeFlag() {
        val method = DexClassMethod("nativeCall", "I", listOf("Ljava/lang/String;"), native = true)

        assertTrue(method.native)
        assertEquals("I", method.returnType)
    }

    @Test
    fun nativeLibFlagsMissingArm64Target() {
        val root = File.createTempFile("native-fingerprint", "")
        root.delete()
        root.mkdirs()
        val apk = File(root, "legacy.apk")
        ZipOutputStream(FileOutputStream(apk)).use { zip ->
            zip.putNextEntry(ZipEntry("lib/armeabi-v7a/liblegacy.so"))
            zip.write(ByteArray(64))
            zip.closeEntry()
        }

        val result = ApkFingerprint.analyze(listOf(ResolvedApk(apk, "single-apk", apk.name))).fingerprint

        assertEquals(1, result.nativeLibs.size)
        assertTrue(result.nativeLibs.first().flags.contains("missing-arm64-abi"))
        assertTrue(result.nativeLibs.first().flags.contains("legacy-32-bit-only"))
    }
}
