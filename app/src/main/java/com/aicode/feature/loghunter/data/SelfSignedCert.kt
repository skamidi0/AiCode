package com.aicode.feature.loghunter.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Date

/**
 * 设备端自签名证书（S-6 修复）。
 *
 * 旧版把签名密钥（assets/inject.p12 + 固定口令）打进 APK：任何拿到修改版 APK 的人
 * 都能用同一把密钥签名恶意应用，且所有用户的「修改版」共用同一身份。
 *
 * 3.0 起改为**每台设备首次注入时本地生成** RSA-2048 密钥对：
 * · 密钥不出现在 APK 里，无从窃取；
 * · 同一设备重复注入复用同一密钥，修改版之间仍可覆盖升级；
 * · 不同设备密钥不同，互不信任。
 *
 * 证书为手写 DER 编码的 X.509 v3 自签名证书（subjectKeyIdentifier 扩展齐全，
 * 满足 apksig v1+v2 签名要求），无需引入 BouncyCastle。
 */
object SelfSignedCert {

    private const val KEY_FILE = "inject_key.p12"
    private const val PASS_FILE = "inject_key.pass"
    private const val CN = "日志猎手注入版"

    /** OID DER 编码 */
    private val OID_SHA256_RSA = byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)
    private val OID_RSA = byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01)
    private val OID_CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
    private val OID_SKI = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x0E)

    /** 生成或读取本机注入签名密钥，返回 (私钥, 证书链) */
    @Synchronized
    fun ensure(filesDir: File): Pair<PrivateKey, List<X509Certificate>> {
        val ksFile = File(filesDir, KEY_FILE)
        val passFile = File(filesDir, PASS_FILE)
        if (ksFile.exists() && passFile.exists()) {
            runCatching {
                val pass = passFile.readText().toCharArray()
                val ks = KeyStore.getInstance("PKCS12")
                ksFile.inputStream().use { ks.load(it, pass) }
                val alias = ks.aliases().nextElement()
                val key = ks.getKey(alias, pass) as PrivateKey
                val chain = ks.getCertificateChain(alias).map { it as X509Certificate }
                if (chain.isNotEmpty()) return key to chain
            }
        }
        // 首次：本地生成新密钥对并持久化（口令随机，仅本机有效）
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        val chain = listOf(buildCert(kp.public as java.security.interfaces.RSAPublicKey, kp.private))
        val pass = java.util.UUID.randomUUID().toString().replace("-", "").take(24).toCharArray()
        runCatching {
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(null, pass)
            ks.setKeyEntry("loghunter_inject", kp.private, pass, chain.toTypedArray())
            ksFile.outputStream().use { ks.store(it, pass) }
            passFile.writeText(String(pass))
        }
        return kp.private to chain
    }

    // ===== 最小 X.509 自签名证书（DER） =====

    private fun buildCert(pub: java.security.interfaces.RSAPublicKey, priv: PrivateKey): X509Certificate {
        val spki = pub.encoded // SubjectPublicKeyInfo，JDK 直接给好了
        val notBefore = Date(System.currentTimeMillis() - 86_400_000L)
        val notAfter = Date(System.currentTimeMillis() + 10_000L * 86_400_000L) // 约 27 年

        val tbs = seq(
            // version v3 = [0] EXPLICIT INTEGER 2（注意：EXPLICIT 内直接是 INTEGER，
            // 不能再套一层 SEQUENCE，否则严格解析器会在 serialNumber 处报
            // "DerValue.getBigIntegerInternal, not expected 48"）。
            explicit(0, intBytes(byteArrayOf(2))),
            // serialNumber：128 位随机正数
            intBytes(randomSerial()),
            // signature AlgorithmIdentifier（外层与 TBS 内一致）
            seq(OID_SHA256_RSA, nullVal()),
            // issuer：CN=日志猎手注入版
            name(CN),
            // validity
            seq(utcTime(notBefore), utcTime(notAfter)),
            // subject：自签名证书 issuer==subject（X.509 TBS 中 validity 之后、
            // subjectPublicKeyInfo 之前必须有独立的 subject Name）。
            name(CN),
            // subjectPublicKeyInfo（原样内嵌）
            raw(spki),
            // extensions [3]：subjectKeyIdentifier = SHA-1(publicKey BIT STRING 内容)
            explicit(3, seq(seq(OID_SKI, octet(octet(sha1(spki.drop(24).toByteArray()))))))
        )
        val sig = Signature.getInstance("SHA256withRSA").run {
            initSign(priv)
            update(tbs)
            sign()
        }
        val cert = seq(
            tbs,
            seq(OID_SHA256_RSA, nullVal()),
            bitString(sig)
        )
        @Suppress("UNCHECKED_CAST")
        val cf = java.security.cert.CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(cert.inputStream()) as X509Certificate
    }

    private fun randomSerial(): ByteArray {
        val b = ByteArray(16)
        SecureRandom().nextBytes(b)
        b[0] = (b[0].toInt() and 0x7F).toByte() // 保证正数
        return b
    }

    private fun sha1(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-1").digest(data)

    // ===== DER 基础件 =====

    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        out.write(len(body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray?): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { p -> if (p != null) body.write(p) }
        return tlv(0x30, body.toByteArray())
    }

    private fun set(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { body.write(it) }
        return tlv(0x31, body.toByteArray())
    }

    private fun explicit(tagNo: Int, content: ByteArray): ByteArray =
        tlv(0xA0 or tagNo, content)

    private fun intBytes(v: ByteArray): ByteArray {
        val stripped = v.dropWhile { it == 0.toByte() && it.toInt() == 0 }
        val b = if (stripped.isEmpty()) byteArrayOf(0) else stripped.toByteArray()
        return tlv(0x02, b)
    }

    private fun nullVal(): ByteArray = tlv(0x05, ByteArray(0))

    private fun octet(data: ByteArray): ByteArray = tlv(0x04, data)

    private fun bitString(data: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0) // 未使用位数
        body.write(data)
        return tlv(0x03, body.toByteArray())
    }

    private fun raw(data: ByteArray): ByteArray = data

    private fun utcTime(d: Date): ByteArray {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val year = java.util.Calendar.getInstance(utc).apply { time = d }.get(java.util.Calendar.YEAR)
        // UTCTime 只覆盖两位年份且必须带 Z；2050 年起改用 GeneralizedTime。
        val generalized = year >= 2050
        val pattern = if (generalized) "yyyyMMddHHmmss'Z'" else "yyMMddHHmmss'Z'"
        val s = java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply { timeZone = utc }.format(d)
        return tlv(if (generalized) 0x18 else 0x17, s.toByteArray(Charsets.US_ASCII))
    }

    private fun name(cn: String): ByteArray =
        // CN 含中文，使用 UTF8String；PrintableString 不能编码非 ASCII 字符。
        seq(set(seq(OID_CN, tlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))
}
