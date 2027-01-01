package com.aicode.feature.smali.domain

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import java.io.File
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * APK 签名与签名自检。
 *
 * 复用与 [com.aicode.feature.loghunter.data.ApkInjector] 相同的 apksig 链路与
 * 本机 RSA 密钥（密钥由 Android 侧通过 `SelfSignedCert.ensure(filesDir)` 取得，
 * 本类只接收 key/chain，保证纯 JVM 可测）。
 *
 * v1 + v2 同时开启；minSdk 24 与既有注入链路保持一致。v3 一期不强制。
 */
object SmaliApkSigner {

    data class VerifyResult(
        val verified: Boolean,
        val v1: Boolean,
        val v2: Boolean,
        val v3: Boolean,
        val errors: List<String>
    )

    fun sign(
        inputAlignedApk: File,
        outputSignedApk: File,
        key: PrivateKey,
        chain: List<X509Certificate>,
        minSdkVersion: Int = 24
    ) {
        outputSignedApk.parentFile?.mkdirs()
        if (outputSignedApk.exists()) outputSignedApk.delete()
        try {
            val signerConfig = ApkSigner.SignerConfig
                .Builder("AiCode-smali-patch", key, chain)
                .build()
            ApkSigner.Builder(listOf(signerConfig))
                .setInputApk(inputAlignedApk)
                .setOutputApk(outputSignedApk)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setMinSdkVersion(minSdkVersion)
                .build()
                .sign()
        } catch (t: Throwable) {
            outputSignedApk.delete()
            throw SmaliPatchException(
                SmaliErrorCode.SIGN_FAILED,
                "APK 签名失败：${t.message ?: t.javaClass.simpleName}"
            )
        }
        if (!outputSignedApk.exists() || outputSignedApk.length() == 0L) {
            throw SmaliPatchException(SmaliErrorCode.SIGN_FAILED, "签名后未生成输出 APK")
        }
    }

    /** 用 apksig 验证产物；任何错误都返回 verified=false（不抛异常，由调用方决定错误码）。 */
    fun verify(apk: File): VerifyResult = try {
        val result = ApkVerifier.Builder(apk).build().verify()
        VerifyResult(
            verified = result.isVerified,
            v1 = result.isVerifiedUsingV1Scheme,
            v2 = result.isVerifiedUsingV2Scheme,
            v3 = result.isVerifiedUsingV3Scheme,
            errors = result.errors?.map { it.toString() }.orEmpty()
        )
    } catch (t: Throwable) {
        VerifyResult(false, false, false, false, listOf(t.message ?: t.javaClass.simpleName))
    }

    /** 签名后强制自检；不通过抛 [SmaliErrorCode.SIGN_VERIFY_FAILED]。 */
    fun verifyOrThrow(apk: File) {
        val r = verify(apk)
        if (!r.verified) {
            throw SmaliPatchException(
                SmaliErrorCode.SIGN_VERIFY_FAILED,
                "签名校验未通过（v1=${r.v1}, v2=${r.v2}, v3=${r.v3}）：${r.errors.joinToString("; ")}"
            )
        }
    }
}
